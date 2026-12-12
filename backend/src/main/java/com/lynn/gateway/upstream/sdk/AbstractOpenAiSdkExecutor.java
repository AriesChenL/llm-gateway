package com.lynn.gateway.upstream.sdk;

import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.protocol.AbstractOpenAiChatAdapter;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.CanonicalTool;
import com.lynn.gateway.protocol.ir.CanonicalUsage;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import com.lynn.gateway.upstream.UpstreamProperties;
import com.openai.client.OpenAIClient;
import com.openai.core.JsonField;
import com.openai.core.JsonValue;
import com.openai.core.http.StreamResponse;
import com.openai.errors.OpenAIServiceException;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionAssistantMessageParam;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionContentPart;
import com.openai.models.chat.completions.ChatCompletionContentPartImage;
import com.openai.models.chat.completions.ChatCompletionContentPartText;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionFunctionTool;
import com.openai.models.chat.completions.ChatCompletionMessage;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.chat.completions.ChatCompletionMessageToolCall;
import com.openai.models.chat.completions.ChatCompletionNamedToolChoice;
import com.openai.models.chat.completions.ChatCompletionStreamOptions;
import com.openai.models.chat.completions.ChatCompletionToolChoiceOption;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;
import com.openai.models.completions.CompletionUsage;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * 基于 OpenAI 官方 Java SDK（{@code com.openai:openai-java}）的 Chat Completions 公共执行基类，
 * 供 {@link OpenAiSdkExecutor} 与 {@link DeepSeekSdkExecutor}（DeepSeek 官方推荐接入方式）复用。
 */
public abstract class AbstractOpenAiSdkExecutor extends AbstractOpenAiClientExecutor {

    protected AbstractOpenAiSdkExecutor(UpstreamProperties properties) {
        super(properties);
    }

    /** 从 OpenAI SDK 的 {@link CompletionUsage} 提取统一用量；子类可覆盖解析厂商原生缓存字段（如 DeepSeek）。 */
    protected CanonicalUsage decodeUsage(CompletionUsage usage) {
        long prompt = usage.promptTokens().orElse(0L);
        long completion = usage.completionTokens().orElse(0L);
        long cacheRead = usage.promptTokensDetails()
                .flatMap(CompletionUsage.PromptTokensDetails::cachedTokens)
                .orElse(0L);
        long cacheWrite = readLongProperty(
                usage.promptTokensDetails().map(CompletionUsage.PromptTokensDetails::_allProperties).orElse(Map.of()),
                "cache_write_tokens");
        long reasoning = usage.completionTokensDetails()
                .flatMap(CompletionUsage.CompletionTokensDetails::reasoningTokens)
                .orElse(0L);
        long input = Math.max(0L, prompt - cacheRead - cacheWrite);
        return new CanonicalUsage(input, completion, Math.max(0L, cacheRead), Math.max(0L, cacheWrite), Math.max(0L, reasoning));
    }

    @Override
    public CanonicalResponse complete(Channel channel, CanonicalRequest request, HttpServletRequest clientRequest)
            throws SdkInvocationException {
        OpenAIClient client = clientFor(channel, properties.nonStreamResponseTimeout());
        ChatCompletionCreateParams params = buildParams(request, false);
        try {
            ChatCompletion completion = client.chat().completions().create(params);
            return decodeResponse(completion, request.model());
        } catch (OpenAIServiceException e) {
            throw toServiceException(e);
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    @Override
    public void stream(Channel channel, CanonicalRequest request, HttpServletRequest clientRequest,
                       SdkStreamCallback callback) throws SdkInvocationException, IOException {
        OpenAIClient client = clientFor(channel, properties.idleTimeout());
        ChatCompletionCreateParams params = buildParams(request, true);

        boolean started = false;
        boolean finished = false;
        boolean sawToolCalls = false;
        Map<Integer, String> toolIds = new HashMap<>();
        Map<Integer, String> toolNames = new HashMap<>();

        try (StreamResponse<ChatCompletionChunk> response = client.chat().completions().createStreaming(params)) {
            var it = response.stream().iterator();
            while (it.hasNext()) {
                ChatCompletionChunk chunk = it.next();
                if (!started) {
                    String id = chunk.id().filter(s -> !s.isBlank()).orElse("chatcmpl-" + shortId());
                    callback.onEvent(new CanonicalStreamEvent.MessageStart(id, request.model()));
                    started = true;
                }

                List<ChatCompletionChunk.Choice> choices = chunk.choices().orElse(List.of());
                if (!choices.isEmpty()) {
                    ChatCompletionChunk.Choice choice = choices.getFirst();
                    ChatCompletionChunk.Choice.Delta delta = choice.delta().orElse(null);
                    if (delta != null) {
                        String reasoning = readReasoningContent(delta._allProperties());
                        if (!reasoning.isEmpty()) {
                            callback.onEvent(new CanonicalStreamEvent.ReasoningDelta(reasoning));
                        }
                        String content = delta.content().orElse("");
                        if (!content.isEmpty()) {
                            callback.onEvent(new CanonicalStreamEvent.TextDelta(content));
                        }
                        for (ChatCompletionChunk.Choice.Delta.ToolCall tc : delta.toolCalls().orElse(List.of())) {
                            sawToolCalls = true;
                            int idx = (int) tc.index().orElse(0L).longValue();
                            String tcId = tc.id().orElse("");
                            String name = tc.function().flatMap(ChatCompletionChunk.Choice.Delta.ToolCall.Function::name).orElse("");
                            if (!tcId.isEmpty()) toolIds.put(idx, tcId);
                            if (!name.isEmpty()) toolNames.put(idx, name);
                            if (!tcId.isEmpty() || !name.isEmpty()) {
                                String resolvedId = toolIds.computeIfAbsent(idx, _ -> "call_" + shortId());
                                callback.onEvent(new CanonicalStreamEvent.ToolCallStart(idx, resolvedId, toolNames.getOrDefault(idx, "")));
                            }
                            String argsDelta = tc.function()
                                    .flatMap(ChatCompletionChunk.Choice.Delta.ToolCall.Function::arguments)
                                    .orElse("");
                            if (!argsDelta.isEmpty()) {
                                String resolvedId = toolIds.computeIfAbsent(idx, _ -> "call_" + shortId());
                                callback.onEvent(new CanonicalStreamEvent.ToolCallArgsDelta(
                                        idx, resolvedId, toolNames.getOrDefault(idx, ""), argsDelta));
                            }
                        }
                    }

                    String finishReason = choice.finishReason().map(Object::toString).orElse("");
                    if (!finishReason.isEmpty() && !finished) {
                        finished = true;
                        callback.onEvent(new CanonicalStreamEvent.MessageEnd(mapFinishReason(finishReason, sawToolCalls)));
                    }
                }

                if (chunk.usage().isPresent()) {
                    callback.onEvent(new CanonicalStreamEvent.UsageDelta(decodeUsage(chunk.usage().get())));
                }
            }
            if (!finished) {
                callback.onEvent(new CanonicalStreamEvent.MessageEnd(sawToolCalls ? StopReason.TOOL_CALLS : StopReason.STOP));
            }
        } catch (OpenAIServiceException e) {
            throw toServiceException(e);
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    private ChatCompletionCreateParams buildParams(CanonicalRequest request, boolean stream) {
        ChatCompletionCreateParams.Builder b = ChatCompletionCreateParams.builder()
                .model(request.model());

        if (stream) {
            b.streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build());
        }

        for (CanonicalMessage sys : request.systemMessages()) {
            String text = sys.joinedText();
            if (!text.isEmpty()) b.addSystemMessage(text);
        }

        for (CanonicalMessage msg : request.messages()) {
            switch (msg.role()) {
                case SYSTEM -> {
                    String text = msg.joinedText();
                    if (!text.isEmpty()) b.addSystemMessage(text);
                }
                case USER -> addUserMessage(b, msg);
                case ASSISTANT -> addAssistantMessage(b, msg);
                case TOOL -> {
                    for (ContentPart part : msg.parts()) {
                        if (part instanceof ContentPart.ToolResultPart tr) {
                            b.addMessage(ChatCompletionToolMessageParam.builder()
                                    .toolCallId(tr.toolCallId() != null ? tr.toolCallId() : "")
                                    .content(tr.content())
                                    .build());
                        }
                    }
                }
            }
        }

        if (request.temperature() != null) b.temperature(request.temperature());
        if (request.topP() != null) b.topP(request.topP());
        if (request.maxTokens() != null) applyMaxTokens(b, request.maxTokens().longValue());
        if (!request.stopSequences().isEmpty()) {
            if (request.stopSequences().size() == 1) {
                b.stop(request.stopSequences().getFirst());
            } else {
                b.stopOfStrings(request.stopSequences());
            }
        }

        for (CanonicalTool t : request.tools()) {
            FunctionDefinition.Builder fn = FunctionDefinition.builder().name(t.name());
            if (t.description() != null && !t.description().isEmpty()) fn.description(t.description());
            if (t.parametersSchema() != null && t.parametersSchema().isObject()) {
                FunctionParameters.Builder fp = FunctionParameters.builder();
                for (Map.Entry<String, JsonNode> e : t.parametersSchema().properties()) {
                    fp.putAdditionalProperty(e.getKey(), JsonValue.fromJsonNode(SdkJsonBridge.toJackson2(e.getValue())));
                }
                fn.parameters(fp.build());
            }
            b.addTool(ChatCompletionFunctionTool.builder().function(fn.build()).build());
        }

        if (request.toolChoice() != null) {
            switch (request.toolChoice().mode()) {
                case AUTO -> b.toolChoice(ChatCompletionToolChoiceOption.Auto.AUTO);
                case NONE -> b.toolChoice(ChatCompletionToolChoiceOption.Auto.NONE);
                case REQUIRED -> b.toolChoice(ChatCompletionToolChoiceOption.Auto.REQUIRED);
                case SPECIFIC -> b.toolChoice(ChatCompletionNamedToolChoice.builder()
                        .function(ChatCompletionNamedToolChoice.Function.builder()
                                .name(request.toolChoice().toolName())
                                .build())
                        .build());
            }
        }

        for (Map.Entry<String, JsonNode> e : request.extraParams().entrySet()) {
            String key = e.getKey();
            JsonNode val = e.getValue();
            if ("reasoning".equals(key) && val != null && val.isObject()) {
                String effort = val.path("effort").asString("");
                if (!effort.isEmpty() && !request.extraParams().containsKey("reasoning_effort")) {
                    b.putAdditionalBodyProperty("reasoning_effort", JsonValue.from(effort));
                }
                continue;
            }
            if (AbstractOpenAiChatAdapter.RESPONSES_ONLY_KEYS.contains(key)) continue;
            b.putAdditionalBodyProperty(key, JsonValue.fromJsonNode(SdkJsonBridge.toJackson2(val)));
        }

        return b.build();
    }

    /** 写入最大输出 token 限制；OpenAI 官方接口使用 {@code max_completion_tokens}，子类可覆盖以兼容仍要求 {@code max_tokens} 的厂商。 */
    protected void applyMaxTokens(ChatCompletionCreateParams.Builder b, long maxTokens) {
        b.maxCompletionTokens(maxTokens);
    }

    private static void addUserMessage(ChatCompletionCreateParams.Builder b, CanonicalMessage msg) {
        List<ContentPart> regular = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            if (part instanceof ContentPart.ToolResultPart tr) {
                b.addMessage(ChatCompletionToolMessageParam.builder()
                        .toolCallId(tr.toolCallId() != null ? tr.toolCallId() : "")
                        .content(tr.content())
                        .build());
            } else {
                regular.add(part);
            }
        }
        if (regular.isEmpty()) return;
        if (regular.size() == 1 && regular.getFirst() instanceof ContentPart.TextPart(String text)) {
            b.addUserMessage(text);
            return;
        }
        List<ChatCompletionContentPart> parts = new ArrayList<>();
        for (ContentPart part : regular) {
            switch (part) {
                case ContentPart.TextPart t -> parts.add(ChatCompletionContentPart.ofText(
                        ChatCompletionContentPartText.builder().text(t.text()).build()));
                case ContentPart.ImagePart img -> {
                    String url = img.resolveUrl();
                    if (url != null && !url.isEmpty()) {
                        parts.add(ChatCompletionContentPart.ofImageUrl(
                                ChatCompletionContentPartImage.builder()
                                        .imageUrl(ChatCompletionContentPartImage.ImageUrl.builder().url(url).build())
                                        .build()));
                    }
                }
                default -> {}
            }
        }
        if (!parts.isEmpty()) b.addUserMessageOfArrayOfContentParts(parts);
    }

    private static void addAssistantMessage(ChatCompletionCreateParams.Builder b, CanonicalMessage msg) {
        StringBuilder text = new StringBuilder();
        List<ChatCompletionMessageToolCall> toolCalls = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            switch (part) {
                case ContentPart.TextPart t -> text.append(t.text());
                case ContentPart.ToolCallPart tc -> {
                    String argsJson = tc.arguments() == null || tc.arguments().isNull() ? "{}" : tc.arguments().toString();
                    toolCalls.add(ChatCompletionMessageToolCall.ofFunction(
                            ChatCompletionMessageFunctionToolCall.builder()
                                    .id(tc.id() != null && !tc.id().isEmpty() ? tc.id() : "call_" + shortId())
                                    .function(ChatCompletionMessageFunctionToolCall.Function.builder()
                                            .name(tc.name())
                                            .arguments(argsJson)
                                            .build())
                                    .build()));
                }
                default -> {} // 历史 reasoning_content 不回传，遵循 DeepSeek / OpenAI 规范
            }
        }
        ChatCompletionAssistantMessageParam.Builder ab = ChatCompletionAssistantMessageParam.builder();
        if (!text.isEmpty() || toolCalls.isEmpty()) {
            ab.content(text.toString());
        }
        if (!toolCalls.isEmpty()) {
            ab.toolCalls(toolCalls);
        }
        b.addMessage(ab.build());
    }

    private CanonicalResponse decodeResponse(ChatCompletion completion, String externalModel) {
        String id = completion.id().filter(s -> !s.isBlank()).orElse("chatcmpl-" + shortId());
        List<ContentPart> parts = new ArrayList<>();
        StopReason stopReason = StopReason.STOP;

        List<ChatCompletion.Choice> choices = completion.choices().orElse(List.of());
        if (!choices.isEmpty()) {
            ChatCompletion.Choice choice = choices.getFirst();
            ChatCompletionMessage msg = choice.message().orElse(null);
            boolean hasTools = false;
            if (msg != null) {
                String reasoning = readReasoningContent(msg._allProperties());
                if (!reasoning.isEmpty()) parts.add(new ContentPart.ReasoningPart(reasoning));
                String content = msg.content().orElse("");
                if (!content.isEmpty()) parts.add(new ContentPart.TextPart(content));
                for (ChatCompletionMessageToolCall tc : msg.toolCalls().orElse(List.of())) {
                    if (tc.isFunction()) {
                        hasTools = true;
                        ChatCompletionMessageFunctionToolCall fnCall = tc.asFunction();
                        String tcId = fnCall.id().filter(s -> !s.isBlank()).orElse("call_" + shortId());
                        String name = fnCall.function().flatMap(ChatCompletionMessageFunctionToolCall.Function::name).orElse("");
                        String rawArgs = fnCall.function().flatMap(ChatCompletionMessageFunctionToolCall.Function::arguments).orElse("{}");
                        parts.add(new ContentPart.ToolCallPart(tcId, name, SdkJsonBridge.parseObjectOrWrap(rawArgs)));
                    }
                }
            }
            String finish = choice.finishReason().map(Object::toString).orElse("");
            stopReason = mapFinishReason(finish, hasTools);
        }

        CanonicalUsage usage = completion.usage().map(this::decodeUsage).orElse(CanonicalUsage.EMPTY);
        return new CanonicalResponse(id, externalModel, parts, stopReason, usage);
    }

    protected static String readReasoningContent(Map<String, JsonValue> props) {
        if (props == null) return "";
        JsonField<?> val = props.get("reasoning_content");
        return val == null ? "" : val.asString().orElse("");
    }

    protected static long readLongProperty(Map<String, JsonValue> props, String key) {
        if (props == null) return 0L;
        JsonField<?> val = props.get(key);
        return val == null ? 0L : val.asNumber().map(Number::longValue).orElse(0L);
    }

    protected static boolean hasNumberProperty(Map<String, JsonValue> props, String key) {
        if (props == null) return false;
        JsonField<?> val = props.get(key);
        return val != null && val.asNumber().isPresent();
    }

    private static StopReason mapFinishReason(String reason, boolean hasTools) {
        if (hasTools && (reason == null || reason.isEmpty() || "stop".equals(reason))) {
            return StopReason.TOOL_CALLS;
        }
        return switch (reason == null ? "" : reason) {
            case "length" -> StopReason.LENGTH;
            case "tool_calls", "function_call" -> StopReason.TOOL_CALLS;
            case "content_filter" -> StopReason.CONTENT_FILTER;
            case "stop", "" -> StopReason.STOP;
            default -> StopReason.OTHER;
        };
    }

    private static String shortId() {
        return SdkJsonBridge.shortId();
    }
}
