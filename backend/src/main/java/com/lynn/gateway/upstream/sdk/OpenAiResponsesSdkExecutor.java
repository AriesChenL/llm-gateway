package com.lynn.gateway.upstream.sdk;

import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.protocol.OpenAiResponsesAdapter;
import com.lynn.gateway.protocol.Protocol;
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
import com.openai.core.JsonValue;
import com.openai.core.http.StreamResponse;
import com.openai.errors.OpenAIServiceException;
import com.openai.models.Reasoning;
import com.openai.models.ReasoningEffort;
import com.openai.models.responses.EasyInputMessage;
import com.openai.models.responses.FunctionTool;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseInputContent;
import com.openai.models.responses.ResponseInputImage;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseInputText;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseOutputMessage;
import com.openai.models.responses.ResponseReasoningItem;
import com.openai.models.responses.ResponseStatus;
import com.openai.models.responses.ResponseStreamEvent;
import com.openai.models.responses.ResponseUsage;
import com.openai.models.responses.ToolChoiceFunction;
import com.openai.models.responses.ToolChoiceOptions;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * 基于 OpenAI 官方 Java SDK（{@code com.openai:openai-java:5.1.0}）的 Responses API 执行器。
 *
 * <ul>
 *   <li>调用官方 {@link OpenAIClient#responses()}（{@code POST /v1/responses}）与 {@link OpenAIClient#models()}（{@code GET /v1/models}）</li>
 *   <li>自动归一化 Base URL：兼容常规域名（自动补全 {@code /v1}）及已含 {@code /v1} 后缀的地址（绝不拼出 {@code /v1/v1}）</li>
 *   <li>SDK 内部重试次数置 0，完整复用网关熔断、{@code Retry-After}、容灾切换与错误映射机制</li>
 * </ul>
 */
@Component
public class OpenAiResponsesSdkExecutor extends AbstractOpenAiClientExecutor {
    private record ToolMeta(int toolIndex, String callId, String name) {}

    public OpenAiResponsesSdkExecutor(UpstreamProperties properties) {
        super(properties);
    }

    @Override
    public Protocol protocol() {
        return Protocol.OPENAI_RESPONSES;
    }

    @Override
    public CanonicalResponse complete(Channel channel, CanonicalRequest request, HttpServletRequest clientRequest)
            throws SdkInvocationException {
        OpenAIClient client = clientFor(channel, properties.nonStreamResponseTimeout());
        ResponseCreateParams params = buildParams(request);
        try {
            Response response = client.responses().create(params);
            return decodeResponse(response, request.model());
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
        ResponseCreateParams params = buildParams(request);

        boolean started = false;
        boolean finished = false;
        boolean sawToolCalls = false;
        int nextToolIndex = 0;
        Map<String, ToolMeta> toolsByItemId = new HashMap<>();
        Map<Integer, ToolMeta> toolsByOutputIndex = new HashMap<>();
        Set<Integer> emittedArgsForTool = new HashSet<>();

        try (StreamResponse<ResponseStreamEvent> stream = client.responses().createStreaming(params)) {
            var it = stream.stream().iterator();
            while (it.hasNext()) {
                ResponseStreamEvent ev = it.next();

                if (ev.created().isPresent() || ev.inProgress().isPresent()) {
                    if (!started) {
                        String id = ev.created().flatMap(e -> e.response().flatMap(Response::id))
                                .or(() -> ev.inProgress().flatMap(e -> e.response().flatMap(Response::id)))
                                .filter(s -> !s.isBlank())
                                .orElse("resp_" + shortId());
                        callback.onEvent(new CanonicalStreamEvent.MessageStart(id, request.model()));
                        started = true;
                    }
                } else if (ev.outputItemAdded().isPresent()) {
                    if (!started) {
                        callback.onEvent(new CanonicalStreamEvent.MessageStart("resp_" + shortId(), request.model()));
                        started = true;
                    }
                    var added = ev.outputItemAdded().get();
                    int outIdx = (int) added.outputIndex().orElse(0L).longValue();
                    ResponseOutputItem item = added.item().orElse(null);
                    if (item != null && item.isFunctionCall()) {
                        sawToolCalls = true;
                        ResponseFunctionToolCall fc = item.asFunctionCall();
                        String itemId = fc.id().orElse("");
                        String callId = firstNonEmpty(fc.callId().orElse(""), itemId, "call_" + shortId());
                        String name = fc.name().orElse("");
                        ToolMeta meta = new ToolMeta(nextToolIndex++, callId, name);
                        toolsByOutputIndex.put(outIdx, meta);
                        if (!itemId.isEmpty()) toolsByItemId.put(itemId, meta);
                        callback.onEvent(new CanonicalStreamEvent.ToolCallStart(meta.toolIndex(), meta.callId(), meta.name()));
                        String initialArgs = fc.arguments().orElse("");
                        if (!initialArgs.isEmpty()) {
                            emittedArgsForTool.add(meta.toolIndex());
                            callback.onEvent(new CanonicalStreamEvent.ToolCallArgsDelta(
                                    meta.toolIndex(), meta.callId(), meta.name(), initialArgs));
                        }
                    }
                } else if (ev.outputTextDelta().isPresent()) {
                    if (!started) {
                        callback.onEvent(new CanonicalStreamEvent.MessageStart("resp_" + shortId(), request.model()));
                        started = true;
                    }
                    String delta = ev.outputTextDelta().get().delta().orElse("");
                    if (!delta.isEmpty()) {
                        callback.onEvent(new CanonicalStreamEvent.TextDelta(delta));
                    }
                } else if (ev.reasoningSummaryTextDelta().isPresent()) {
                    if (!started) {
                        callback.onEvent(new CanonicalStreamEvent.MessageStart("resp_" + shortId(), request.model()));
                        started = true;
                    }
                    String delta = ev.reasoningSummaryTextDelta().get().delta().orElse("");
                    if (!delta.isEmpty()) {
                        callback.onEvent(new CanonicalStreamEvent.ReasoningDelta(delta));
                    }
                } else if (ev.reasoningTextDelta().isPresent()) {
                    if (!started) {
                        callback.onEvent(new CanonicalStreamEvent.MessageStart("resp_" + shortId(), request.model()));
                        started = true;
                    }
                    String delta = ev.reasoningTextDelta().get().delta().orElse("");
                    if (!delta.isEmpty()) {
                        callback.onEvent(new CanonicalStreamEvent.ReasoningDelta(delta));
                    }
                } else if (ev.functionCallArgumentsDelta().isPresent()) {
                    if (!started) {
                        callback.onEvent(new CanonicalStreamEvent.MessageStart("resp_" + shortId(), request.model()));
                        started = true;
                    }
                    var d = ev.functionCallArgumentsDelta().get();
                    String itemId = d.itemId().orElse("");
                    int outIdx = (int) d.outputIndex().orElse(-1L).longValue();
                    ToolMeta meta = resolveTool(toolsByItemId, toolsByOutputIndex, itemId, outIdx);
                    if (meta == null) {
                        sawToolCalls = true;
                        meta = new ToolMeta(nextToolIndex++, firstNonEmpty(itemId, "call_" + shortId()), "");
                        if (outIdx >= 0) toolsByOutputIndex.put(outIdx, meta);
                        if (!itemId.isEmpty()) toolsByItemId.put(itemId, meta);
                        callback.onEvent(new CanonicalStreamEvent.ToolCallStart(meta.toolIndex(), meta.callId(), meta.name()));
                    }
                    String delta = d.delta().orElse("");
                    if (!delta.isEmpty()) {
                        emittedArgsForTool.add(meta.toolIndex());
                        callback.onEvent(new CanonicalStreamEvent.ToolCallArgsDelta(
                                meta.toolIndex(), meta.callId(), meta.name(), delta));
                    }
                } else if (ev.functionCallArgumentsDone().isPresent()) {
                    var done = ev.functionCallArgumentsDone().get();
                    String itemId = done.itemId().orElse("");
                    int outIdx = (int) done.outputIndex().orElse(-1L).longValue();
                    ToolMeta meta = resolveTool(toolsByItemId, toolsByOutputIndex, itemId, outIdx);
                    String args = done.arguments().orElse("");
                    if (meta != null && !emittedArgsForTool.contains(meta.toolIndex()) && !args.isEmpty()) {
                        emittedArgsForTool.add(meta.toolIndex());
                        callback.onEvent(new CanonicalStreamEvent.ToolCallArgsDelta(
                                meta.toolIndex(), meta.callId(), meta.name(), args));
                    }
                } else if (ev.outputItemDone().isPresent()) {
                    var done = ev.outputItemDone().get();
                    int outIdx = (int) done.outputIndex().orElse(-1L).longValue();
                    ResponseOutputItem item = done.item().orElse(null);
                    if (item != null && item.isFunctionCall()) {
                        sawToolCalls = true;
                        ResponseFunctionToolCall fc = item.asFunctionCall();
                        String itemId = fc.id().orElse("");
                        ToolMeta existing = resolveTool(toolsByItemId, toolsByOutputIndex, itemId, outIdx);
                        String args = fc.arguments().orElse("");
                        if (existing == null) {
                            if (!started) {
                                callback.onEvent(new CanonicalStreamEvent.MessageStart("resp_" + shortId(), request.model()));
                                started = true;
                            }
                            String callId = firstNonEmpty(fc.callId().orElse(""), itemId, "call_" + shortId());
                            String name = fc.name().orElse("");
                            ToolMeta meta = new ToolMeta(nextToolIndex++, callId, name);
                            if (outIdx >= 0) toolsByOutputIndex.put(outIdx, meta);
                            if (!itemId.isEmpty()) toolsByItemId.put(itemId, meta);
                            emittedArgsForTool.add(meta.toolIndex());
                            callback.onEvent(new CanonicalStreamEvent.ToolCallComplete(
                                    meta.toolIndex(), meta.callId(), meta.name(), SdkJsonBridge.parseObjectOrWrap(args)));
                        } else if (!emittedArgsForTool.contains(existing.toolIndex()) && !args.isEmpty()) {
                            emittedArgsForTool.add(existing.toolIndex());
                            callback.onEvent(new CanonicalStreamEvent.ToolCallArgsDelta(
                                    existing.toolIndex(), existing.callId(), existing.name(), args));
                        }
                    }
                } else if (ev.completed().isPresent() || ev.incomplete().isPresent()) {
                    Response resp = ev.completed().flatMap(e -> e.response())
                            .or(() -> ev.incomplete().flatMap(e -> e.response()))
                            .orElse(null);
                    if (!started) {
                        String id = resp != null ? resp.id().filter(s -> !s.isBlank()).orElse("resp_" + shortId()) : "resp_" + shortId();
                        callback.onEvent(new CanonicalStreamEvent.MessageStart(id, request.model()));
                        started = true;
                    }
                    if (resp != null && resp.usage().isPresent()) {
                        callback.onEvent(new CanonicalStreamEvent.UsageDelta(decodeUsage(resp.usage().get())));
                    }
                    if (!finished) {
                        finished = true;
                        String status = resp != null
                                ? resp.status().map(ResponseStatus::asString).orElse(ev.incomplete().isPresent() ? "incomplete" : "completed")
                                : (ev.incomplete().isPresent() ? "incomplete" : "completed");
                        String incompleteReason = resp != null
                                ? resp.incompleteDetails().flatMap(d -> d.reason().map(r -> r.asString())).orElse("")
                                : "";
                        callback.onEvent(new CanonicalStreamEvent.MessageEnd(
                                mapStopReason(status, incompleteReason, sawToolCalls)));
                    }
                } else if (ev.failed().isPresent()) {
                    Response resp = ev.failed().get().response().orElse(null);
                    if (resp != null && resp.usage().isPresent()) {
                        callback.onEvent(new CanonicalStreamEvent.UsageDelta(decodeUsage(resp.usage().get())));
                    }
                    throw SdkInvocationException.brokenStream("upstream reported failure: "
                            + (resp == null ? "unknown" : resp.error().map(Object::toString).orElse("unknown")));
                } else if (ev.error().isPresent()) {
                    throw SdkInvocationException.brokenStream("upstream reported failure: " + ev.error().get().message());
                }
            }
            if (!finished) {
                throw SdkInvocationException.brokenStream("upstream closed the stream before it finished");
            }
        } catch (OpenAIServiceException e) {
            throw toServiceException(e);
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    private static ResponseCreateParams buildParams(CanonicalRequest request) {
        ResponseCreateParams.Builder b = ResponseCreateParams.builder()
                .model(request.model());

        String instructions = request.joinedSystemText();
        if (!instructions.isEmpty()) {
            b.instructions(instructions);
        }

        List<ResponseInputItem> items = new ArrayList<>();
        for (CanonicalMessage msg : request.messages()) {
            switch (msg.role()) {
                case SYSTEM -> {
                    String text = msg.joinedText();
                    if (!text.isEmpty()) {
                        items.add(ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder()
                                .role(EasyInputMessage.Role.SYSTEM)
                                .content(text)
                                .build()));
                    }
                }
                case USER -> addUserItems(items, msg);
                case ASSISTANT -> addAssistantItems(items, msg);
                case TOOL -> {
                    for (ContentPart part : msg.parts()) {
                        if (part instanceof ContentPart.ToolResultPart tr) {
                            items.add(buildFunctionCallOutput(tr));
                        }
                    }
                }
            }
        }
        if (items.isEmpty()) {
            items.add(ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder()
                    .role(EasyInputMessage.Role.USER)
                    .content("")
                    .build()));
        }
        b.inputOfResponse(items);

        if (request.temperature() != null) b.temperature(request.temperature());
        if (request.topP() != null) b.topP(request.topP());
        if (request.maxTokens() != null) b.maxOutputTokens(request.maxTokens().longValue());

        for (CanonicalTool t : request.tools()) {
            FunctionTool.Parameters.Builder fp = FunctionTool.Parameters.builder();
            if (t.parametersSchema() != null && t.parametersSchema().isObject()) {
                for (Map.Entry<String, JsonNode> e : t.parametersSchema().properties()) {
                    fp.putAdditionalProperty(e.getKey(), JsonValue.fromJsonNode(SdkJsonBridge.toJackson2(e.getValue())));
                }
            } else {
                fp.putAdditionalProperty("type", JsonValue.from("object"));
                fp.putAdditionalProperty("properties", JsonValue.from(Map.of()));
            }
            FunctionTool.Builder ft = FunctionTool.builder()
                    .name(t.name())
                    .parameters(fp.build())
                    .strict(false);
            if (t.description() != null && !t.description().isEmpty()) {
                ft.description(t.description());
            }
            b.addTool(ft.build());
        }

        if (request.toolChoice() != null) {
            switch (request.toolChoice().mode()) {
                case AUTO -> b.toolChoice(ToolChoiceOptions.AUTO);
                case NONE -> b.toolChoice(ToolChoiceOptions.NONE);
                case REQUIRED -> b.toolChoice(ToolChoiceOptions.REQUIRED);
                case SPECIFIC -> b.toolChoice(ToolChoiceFunction.builder()
                        .name(request.toolChoice().toolName())
                        .build());
            }
        }

        JsonNode reasoningNode = request.extraParams().get("reasoning");
        if (reasoningNode != null && reasoningNode.isObject()) {
            Reasoning.Builder rb = Reasoning.builder();
            String effort = reasoningNode.path("effort").asString("");
            if (!effort.isEmpty()) rb.effort(ReasoningEffort.of(effort));
            String summary = reasoningNode.path("summary").asString("");
            if (!summary.isEmpty()) rb.summary(Reasoning.Summary.of(summary));
            for (Map.Entry<String, JsonNode> e : reasoningNode.properties()) {
                if (!"effort".equals(e.getKey()) && !"summary".equals(e.getKey())) {
                    rb.putAdditionalProperty(e.getKey(), JsonValue.fromJsonNode(SdkJsonBridge.toJackson2(e.getValue())));
                }
            }
            b.reasoning(rb.build());
        } else {
            JsonNode effortNode = request.extraParams().get("reasoning_effort");
            if (effortNode != null && effortNode.isString() && !effortNode.asString("").isEmpty()) {
                b.reasoning(Reasoning.builder().effort(ReasoningEffort.of(effortNode.asString())).build());
            }
        }

        for (Map.Entry<String, JsonNode> e : request.extraParams().entrySet()) {
            if (OpenAiResponsesAdapter.RESPONSES_EXTRA_KEYS.contains(e.getKey())
                    && e.getValue() != null && !e.getValue().isNull()) {
                b.putAdditionalBodyProperty(e.getKey(), JsonValue.fromJsonNode(SdkJsonBridge.toJackson2(e.getValue())));
            }
        }

        return b.build();
    }

    private static void addUserItems(List<ResponseInputItem> items, CanonicalMessage msg) {
        List<ContentPart> regular = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            if (part instanceof ContentPart.ToolResultPart tr) {
                items.add(buildFunctionCallOutput(tr));
            } else {
                regular.add(part);
            }
        }
        if (regular.isEmpty()) return;
        if (regular.size() == 1 && regular.getFirst() instanceof ContentPart.TextPart(String text)) {
            items.add(ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder()
                    .role(EasyInputMessage.Role.USER)
                    .content(text)
                    .build()));
            return;
        }
        List<ResponseInputContent> contents = new ArrayList<>();
        for (ContentPart part : regular) {
            switch (part) {
                case ContentPart.TextPart t -> contents.add(ResponseInputContent.ofInputText(
                        ResponseInputText.builder().text(t.text()).build()));
                case ContentPart.ImagePart img -> {
                    String url = img.resolveUrl();
                    if (url != null && !url.isEmpty()) {
                        contents.add(ResponseInputContent.ofInputImage(ResponseInputImage.builder()
                                .detail(ResponseInputImage.Detail.AUTO)
                                .imageUrl(url)
                                .build()));
                    }
                }
                default -> {}
            }
        }
        if (!contents.isEmpty()) {
            items.add(ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder()
                    .role(EasyInputMessage.Role.USER)
                    .contentOfResponseInputMessageContentList(contents)
                    .build()));
        }
    }

    private static void addAssistantItems(List<ResponseInputItem> items, CanonicalMessage msg) {
        StringBuilder text = new StringBuilder();
        List<ContentPart.ToolCallPart> toolCalls = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            switch (part) {
                case ContentPart.TextPart t -> text.append(t.text());
                case ContentPart.ToolCallPart tc -> toolCalls.add(tc);
                default -> {}
            }
        }
        if (!text.isEmpty() || toolCalls.isEmpty()) {
            items.add(ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder()
                    .role(EasyInputMessage.Role.ASSISTANT)
                    .content(text.toString())
                    .build()));
        }
        for (ContentPart.ToolCallPart tc : toolCalls) {
            String argsJson = tc.arguments() == null || tc.arguments().isNull() ? "{}" : tc.arguments().toString();
            items.add(ResponseInputItem.ofFunctionCall(ResponseFunctionToolCall.builder()
                    .callId(tc.id() != null && !tc.id().isEmpty() ? tc.id() : "call_" + shortId())
                    .name(tc.name())
                    .arguments(argsJson)
                    .build()));
        }
    }

    private static ResponseInputItem buildFunctionCallOutput(ContentPart.ToolResultPart tr) {
        return ResponseInputItem.ofFunctionCallOutput(ResponseInputItem.FunctionCallOutput.builder()
                .callId(tr.toolCallId() != null ? tr.toolCallId() : "")
                .output(tr.content())
                .build());
    }

    private static CanonicalResponse decodeResponse(Response response, String externalModel) {
        String id = response.id().filter(s -> !s.isBlank()).orElse("resp_" + shortId());
        List<ContentPart> parts = new ArrayList<>();
        boolean hasToolCalls = false;

        for (ResponseOutputItem item : response.output().orElse(List.of())) {
            if (item.isReasoning()) {
                String reasoningText = extractReasoningText(item.asReasoning());
                if (!reasoningText.isEmpty()) {
                    parts.add(new ContentPart.ReasoningPart(reasoningText));
                }
            } else if (item.isMessage()) {
                for (ResponseOutputMessage.Content c : item.asMessage().content().orElse(List.of())) {
                    if (c.isOutputText()) {
                        String text = c.asOutputText().text().orElse("");
                        if (!text.isEmpty()) parts.add(new ContentPart.TextPart(text));
                    } else if (c.isRefusal()) {
                        String refusal = c.asRefusal().refusal().orElse("");
                        if (!refusal.isEmpty()) parts.add(new ContentPart.TextPart(refusal));
                    }
                }
            } else if (item.isFunctionCall()) {
                hasToolCalls = true;
                ResponseFunctionToolCall fc = item.asFunctionCall();
                String callId = firstNonEmpty(fc.callId().orElse(""), fc.id().orElse(""), "call_" + shortId());
                String name = fc.name().orElse("");
                String rawArgs = fc.arguments().orElse("{}");
                parts.add(new ContentPart.ToolCallPart(callId, name, SdkJsonBridge.parseObjectOrWrap(rawArgs)));
            }
        }

        String status = response.status().map(ResponseStatus::asString).orElse("");
        String incompleteReason = response.incompleteDetails()
                .flatMap(d -> d.reason().map(r -> r.asString()))
                .orElse("");
        StopReason stopReason = mapStopReason(status, incompleteReason, hasToolCalls);
        CanonicalUsage usage = response.usage().map(OpenAiResponsesSdkExecutor::decodeUsage).orElse(CanonicalUsage.EMPTY);
        return new CanonicalResponse(id, externalModel, parts, stopReason, usage);
    }

    private static String extractReasoningText(ResponseReasoningItem item) {
        StringBuilder sb = new StringBuilder();
        for (ResponseReasoningItem.Summary s : item.summary().orElse(List.of())) {
            String t = s.text().orElse("");
            if (!t.isEmpty()) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(t);
            }
        }
        if (!sb.isEmpty()) return sb.toString();
        for (ResponseReasoningItem.Content c : item.content().orElse(List.of())) {
            String t = c.text().orElse("");
            if (!t.isEmpty()) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(t);
            }
        }
        return sb.toString();
    }

    private static CanonicalUsage decodeUsage(ResponseUsage usage) {
        long inputTotal = usage.inputTokens().orElse(0L);
        long output = usage.outputTokens().orElse(0L);
        long cacheRead = usage.inputTokensDetails()
                .flatMap(ResponseUsage.InputTokensDetails::cachedTokens)
                .orElse(0L);
        long cacheWrite = usage.inputTokensDetails()
                .flatMap(ResponseUsage.InputTokensDetails::cacheWriteTokens)
                .orElse(0L);
        long reasoning = usage.outputTokensDetails()
                .flatMap(ResponseUsage.OutputTokensDetails::reasoningTokens)
                .orElse(0L);
        long input = Math.max(0L, inputTotal - cacheRead - cacheWrite);
        return new CanonicalUsage(input, Math.max(0L, output),
                Math.max(0L, cacheRead), Math.max(0L, cacheWrite), Math.max(0L, reasoning));
    }

    private static StopReason mapStopReason(String status, String incompleteReason, boolean hasToolCalls) {
        if ("incomplete".equals(status)) {
            if ("content_filter".equals(incompleteReason)) return StopReason.CONTENT_FILTER;
            return StopReason.LENGTH;
        }
        if ("failed".equals(status) || "cancelled".equals(status)) {
            return StopReason.OTHER;
        }
        return hasToolCalls ? StopReason.TOOL_CALLS : StopReason.STOP;
    }

    private static ToolMeta resolveTool(Map<String, ToolMeta> byItemId, Map<Integer, ToolMeta> byOutputIdx,
                                        String itemId, int outIdx) {
        if (itemId != null && !itemId.isEmpty() && byItemId.containsKey(itemId)) {
            return byItemId.get(itemId);
        }
        return outIdx >= 0 ? byOutputIdx.get(outIdx) : null;
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    private static String shortId() {
        return SdkJsonBridge.shortId();
    }
}
