package com.lynn.gateway.protocol;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.CanonicalTool;
import com.lynn.gateway.protocol.ir.CanonicalToolChoice;
import com.lynn.gateway.protocol.ir.CanonicalUsage;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import com.lynn.gateway.protocol.ir.StreamDecoder;
import com.lynn.gateway.protocol.ir.StreamEncoder;
import jakarta.servlet.http.HttpServletRequest;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * OpenAI Chat Completions 线格式公共基类，供 {@link OpenAiChatAdapter}、{@link DeepSeekChatAdapter}
 * 与 {@link GlmChatAdapter} 复用消息编解码、工具调用、流式 SSE 与推理字段（{@code reasoning_content}）适配逻辑。
 */
public abstract class AbstractOpenAiChatAdapter implements ProtocolAdapter {
    protected static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Set<String> HANDLED_REQUEST_KEYS = Set.of(
            "model", "stream", "stream_options", "messages", "tools", "tool_choice",
            "temperature", "top_p", "max_tokens", "max_completion_tokens", "stop");

    /** 仅属于 OpenAI Responses API 的字段，跨协议路由到 Chat Completions 时不直接透传（与 SDK 执行器共享）。 */
    public static final Set<String> RESPONSES_ONLY_KEYS = Set.of(
            "reasoning", "previous_response_id", "instructions", "input", "max_output_tokens",
            "truncation", "include", "text", "max_tool_calls", "prompt_cache_key",
            "safety_identifier", "background", "conversation", "prompt");

    /** 为支持 {@code stream_options.include_usage} 的 OpenAI 兼容协议开启流式用量统计。 */
    protected static void enableStreamUsage(ObjectNode body, boolean stream) {
        if (!stream) return;
        ObjectNode opts = body.path("stream_options").isObject()
                ? (ObjectNode) body.get("stream_options") : body.putObject("stream_options");
        opts.put("include_usage", true);
    }

    @Override
    public String clientKey(HttpServletRequest request) {
        return ProtocolAdapter.bearerToken(request);
    }

    /** 不带 max_tokens：新模型只认 max_completion_tokens，兼容接口又不一定认它，回复一句话的开销可以忽略。 */
    @Override
    public ObjectNode probeBody(String upstreamModel) {
        ObjectNode body = JsonNodeFactory.instance.objectNode().put("model", upstreamModel);
        body.putArray("messages").addObject().put("role", "user").put("content", "ping");
        return body;
    }

    @Override
    public void applyUpstreamHeaders(HttpRequest.Builder upstream, String upstreamKey, HttpServletRequest client) {
        upstream.header("Authorization", "Bearer " + upstreamKey);
    }

    /** 开头的 system/developer 消息加上第一条其他消息：从第一轮起就保持不变。 */
    @Override
    public String conversationPrefix(ObjectNode body) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode m : body.path("messages")) {
            sb.append(m);
            String role = m.path("role").asString("");
            if (!role.equals("system") && !role.equals("developer")) break;
        }
        return sb.toString();
    }

    /** prompt_tokens 包含缓存 token，减掉之后才是未命中缓存的输入。 */
    @Override
    public void readUsage(JsonNode node, Usage usage) {
        JsonNode u = node.path("usage");
        if (!u.isObject()) return;
        JsonNode details = u.path("prompt_tokens_details");
        usage.cacheRead = details.path("cached_tokens").asLong(0);
        usage.cacheWrite = details.path("cache_write_tokens").asLong(0);
        // 简化处理：假设 prompt_tokens 也包含 cache_write_tokens（OpenAI 文档没写明），需要拿真实账单核对
        usage.input = Math.max(0, u.path("prompt_tokens").asLong(0) - usage.cacheRead - usage.cacheWrite);
        usage.output = u.path("completion_tokens").asLong(0);
    }

    /** 读取完整统一用量（含 reasoning_tokens）。 */
    protected CanonicalUsage readCanonicalUsage(JsonNode node) {
        JsonNode u = node.path("usage");
        if (!u.isObject()) return CanonicalUsage.EMPTY;
        Usage usage = new Usage();
        readUsage(node, usage);
        long reasoning = u.path("completion_tokens_details").path("reasoning_tokens").asLong(0);
        return CanonicalUsage.from(usage, reasoning);
    }

    @Override
    public String errorBody(String type, String message) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.putObject("error").put("type", type).put("message", message);
        return root.toString();
    }

    @Override
    public String extractErrorMessage(byte[] body) {
        if (body == null || body.length == 0) return "upstream returned an error";
        String raw = new String(body, StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) return "upstream returned an error";
        try {
            JsonNode root = JSON.readTree(raw);
            JsonNode err = root.path("error");
            if (err.isObject()) {
                String msg = err.path("message").asString("");
                String code = err.path("code").asString("");
                if (!msg.isEmpty() && !code.isEmpty()) return "[" + code + "] " + msg;
                if (!msg.isEmpty()) return msg;
            } else if (err.isString() && !err.asString().isEmpty()) {
                return err.asString();
            }
            String topMsg = root.path("message").asString("");
            if (!topMsg.isEmpty()) return topMsg;
            String msg = root.path("msg").asString("");
            if (!msg.isEmpty()) return msg;
        } catch (JacksonException ignored) {
            // 非 JSON 错误体按原文返回
        }
        return raw;
    }

    // ---------- IR 解码：OpenAI Chat Completions 请求 → CanonicalRequest ----------

    @Override
    public CanonicalRequest decodeRequest(ObjectNode body, String upstreamModel, boolean stream) {
        List<CanonicalMessage> systemMessages = new ArrayList<>();
        List<CanonicalMessage> messages = new ArrayList<>();

        for (JsonNode m : body.path("messages")) {
            if (!m.isObject()) continue;
            String role = m.path("role").asString("");
            switch (role) {
                case "system", "developer" -> {
                    String text = extractTextContent(m.get("content"));
                    if (!text.isEmpty()) {
                        systemMessages.add(new CanonicalMessage(CanonicalMessage.Role.SYSTEM,
                                List.of(new ContentPart.TextPart(text))));
                    }
                }
                case "user" -> {
                    List<ContentPart> parts = decodeUserContent(m.get("content"));
                    messages.add(new CanonicalMessage(CanonicalMessage.Role.USER, parts));
                }
                case "assistant" -> {
                    List<ContentPart> parts = new ArrayList<>();
                    String reasoning = m.path("reasoning_content").asString("");
                    if (!reasoning.isEmpty()) parts.add(new ContentPart.ReasoningPart(reasoning));
                    String text = extractTextContent(m.get("content"));
                    if (!text.isEmpty()) parts.add(new ContentPart.TextPart(text));
                    for (JsonNode tc : m.path("tool_calls")) {
                        if (!tc.isObject()) continue;
                        String id = tc.path("id").asString("");
                        JsonNode fn = tc.path("function");
                        String name = fn.path("name").asString("");
                        JsonNode args = parseArgumentsJson(fn.path("arguments").asString(""));
                        parts.add(new ContentPart.ToolCallPart(id, name, args));
                    }
                    messages.add(new CanonicalMessage(CanonicalMessage.Role.ASSISTANT, parts));
                }
                case "tool" -> {
                    String toolCallId = m.path("tool_call_id").asString("");
                    String name = m.path("name").asString("");
                    String content = extractTextContent(m.get("content"));
                    messages.add(new CanonicalMessage(CanonicalMessage.Role.TOOL, List.of(
                            new ContentPart.ToolResultPart(toolCallId, name.isEmpty() ? null : name, content, false))));
                }
                default -> {
                    String text = extractTextContent(m.get("content"));
                    if (!text.isEmpty()) {
                        messages.add(new CanonicalMessage(CanonicalMessage.Role.USER,
                                List.of(new ContentPart.TextPart(text))));
                    }
                }
            }
        }

        List<CanonicalTool> tools = new ArrayList<>();
        for (JsonNode t : body.path("tools")) {
            if (!t.isObject()) continue;
            JsonNode fn = t.path("function").isObject() ? t.path("function") : t;
            String name = fn.path("name").asString("");
            if (!name.isEmpty()) {
                tools.add(new CanonicalTool(name, fn.path("description").asString(""), fn.get("parameters")));
            }
        }

        CanonicalToolChoice toolChoice = decodeToolChoice(body.get("tool_choice"));
        Double temperature = body.path("temperature").isNumber() ? body.get("temperature").asDouble() : null;
        Double topP = body.path("top_p").isNumber() ? body.get("top_p").asDouble() : null;
        Integer maxTokens = null;
        if (body.path("max_tokens").isNumber()) {
            maxTokens = body.get("max_tokens").asInt();
        } else if (body.path("max_completion_tokens").isNumber()) {
            maxTokens = body.get("max_completion_tokens").asInt();
        }

        List<String> stopSequences = new ArrayList<>();
        JsonNode stop = body.get("stop");
        if (stop != null && stop.isString()) {
            stopSequences.add(stop.asString());
        } else if (stop != null && stop.isArray()) {
            for (JsonNode s : stop) {
                if (s.isString()) stopSequences.add(s.asString());
            }
        }

        Map<String, JsonNode> extraParams = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> e : body.properties()) {
            if (!HANDLED_REQUEST_KEYS.contains(e.getKey())) {
                extraParams.put(e.getKey(), e.getValue());
            }
        }

        return new CanonicalRequest(upstreamModel, stream, systemMessages, messages, tools, toolChoice,
                temperature, topP, maxTokens, stopSequences, extraParams);
    }

    // ---------- IR 编码：CanonicalRequest → OpenAI Chat Completions 请求 ----------

    @Override
    public ObjectNode encodeRequest(CanonicalRequest request) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> e : request.extraParams().entrySet()) {
            String key = e.getKey();
            JsonNode val = e.getValue();
            if ("reasoning".equals(key) && val != null && val.isObject()) {
                String effort = val.path("effort").asString("");
                if (!effort.isEmpty() && !request.extraParams().containsKey("reasoning_effort")) {
                    body.put("reasoning_effort", effort);
                }
                continue;
            }
            if (RESPONSES_ONLY_KEYS.contains(key)) continue;
            body.set(key, val);
        }
        body.put("model", request.model());
        if (request.stream()) {
            body.put("stream", true);
        } else {
            body.remove("stream");
            body.remove("stream_options");
        }

        ArrayNode messagesArr = body.putArray("messages");
        for (CanonicalMessage sys : request.systemMessages()) {
            String text = sys.joinedText();
            if (!text.isEmpty()) {
                messagesArr.addObject().put("role", "system").put("content", text);
            }
        }

        for (CanonicalMessage msg : request.messages()) {
            switch (msg.role()) {
                case SYSTEM -> {
                    String text = msg.joinedText();
                    if (!text.isEmpty()) messagesArr.addObject().put("role", "system").put("content", text);
                }
                case USER -> encodeUserMessage(messagesArr, msg);
                case ASSISTANT -> encodeAssistantMessage(messagesArr, msg);
                case TOOL -> {
                    for (ContentPart part : msg.parts()) {
                        if (part instanceof ContentPart.ToolResultPart tr) {
                            ObjectNode tm = messagesArr.addObject().put("role", "tool");
                            if (tr.toolCallId() != null) tm.put("tool_call_id", tr.toolCallId());
                            if (tr.name() != null && !tr.name().isEmpty()) tm.put("name", tr.name());
                            tm.put("content", tr.content());
                        }
                    }
                }
            }
        }

        if (request.temperature() != null) body.put("temperature", request.temperature());
        if (request.topP() != null) body.put("top_p", request.topP());
        if (request.maxTokens() != null) body.put("max_tokens", request.maxTokens());
        if (!request.stopSequences().isEmpty()) {
            if (request.stopSequences().size() == 1) {
                body.put("stop", request.stopSequences().getFirst());
            } else {
                ArrayNode stopArr = body.putArray("stop");
                request.stopSequences().forEach(stopArr::add);
            }
        }

        if (!request.tools().isEmpty()) {
            ArrayNode toolsArr = body.putArray("tools");
            for (CanonicalTool t : request.tools()) {
                ObjectNode toolObj = toolsArr.addObject().put("type", "function");
                ObjectNode fn = toolObj.putObject("function").put("name", t.name());
                if (t.description() != null && !t.description().isEmpty()) fn.put("description", t.description());
                if (t.parametersSchema() != null && !t.parametersSchema().isNull()) {
                    fn.set("parameters", t.parametersSchema());
                } else {
                    fn.putObject("parameters").put("type", "object").putObject("properties");
                }
            }
        }

        if (request.toolChoice() != null) {
            switch (request.toolChoice().mode()) {
                case AUTO -> body.put("tool_choice", "auto");
                case NONE -> body.put("tool_choice", "none");
                case REQUIRED -> body.put("tool_choice", "required");
                case SPECIFIC -> {
                    ObjectNode tc = body.putObject("tool_choice").put("type", "function");
                    tc.putObject("function").put("name", request.toolChoice().toolName());
                }
            }
        }

        prepare(body, request.stream());
        return body;
    }

    // ---------- IR 解码：OpenAI Chat Completions 非流式响应 → CanonicalResponse ----------

    @Override
    public CanonicalResponse decodeResponse(JsonNode node, String externalModel) {
        String id = node.path("id").asString("");
        if (id.isEmpty()) id = "chatcmpl-" + shortId();
        List<ContentPart> parts = new ArrayList<>();
        StopReason stopReason = StopReason.STOP;

        JsonNode choice = node.path("choices").path(0);
        if (choice.isObject()) {
            JsonNode message = choice.path("message");
            String reasoning = message.path("reasoning_content").asString("");
            if (!reasoning.isEmpty()) parts.add(new ContentPart.ReasoningPart(reasoning));
            String content = message.path("content").asString("");
            if (!content.isEmpty()) parts.add(new ContentPart.TextPart(content));
            boolean hasTools = false;
            for (JsonNode tc : message.path("tool_calls")) {
                if (!tc.isObject()) continue;
                hasTools = true;
                String tcId = tc.path("id").asString("");
                if (tcId.isEmpty()) tcId = "call_" + shortId();
                JsonNode fn = tc.path("function");
                String name = fn.path("name").asString("");
                JsonNode args = parseArgumentsJson(fn.path("arguments").asString(""));
                parts.add(new ContentPart.ToolCallPart(tcId, name, args));
            }
            stopReason = mapOpenAiFinishReason(choice.path("finish_reason").asString(""), hasTools);
        }

        return new CanonicalResponse(id, externalModel, parts, stopReason, readCanonicalUsage(node));
    }

    // ---------- IR 编码：CanonicalResponse → OpenAI Chat Completions 非流式响应 ----------

    @Override
    public ObjectNode encodeResponse(CanonicalResponse response) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("id", response.id() != null && !response.id().isEmpty() ? response.id() : "chatcmpl-" + shortId());
        root.put("object", "chat.completion");
        root.put("created", Instant.now().getEpochSecond());
        root.put("model", response.model());

        StringBuilder text = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        List<ContentPart.ToolCallPart> toolCalls = new ArrayList<>();
        for (ContentPart part : response.content()) {
            switch (part) {
                case ContentPart.TextPart t -> text.append(t.text());
                case ContentPart.ReasoningPart r -> reasoning.append(r.text());
                case ContentPart.ToolCallPart tc -> toolCalls.add(tc);
                default -> {}
            }
        }

        ArrayNode choices = root.putArray("choices");
        ObjectNode choice = choices.addObject().put("index", 0);
        ObjectNode message = choice.putObject("message").put("role", "assistant");
        if (!reasoning.isEmpty()) {
            message.put("reasoning_content", reasoning.toString());
        }
        if (text.isEmpty() && !toolCalls.isEmpty()) {
            message.putNull("content");
        } else {
            message.put("content", text.toString());
        }
        if (!toolCalls.isEmpty()) {
            ArrayNode tcArr = message.putArray("tool_calls");
            for (ContentPart.ToolCallPart tc : toolCalls) {
                ObjectNode tcNode = tcArr.addObject()
                        .put("id", tc.id() != null && !tc.id().isEmpty() ? tc.id() : "call_" + shortId())
                        .put("type", "function");
                tcNode.putObject("function")
                        .put("name", tc.name())
                        .put("arguments", stringifyArguments(tc.arguments()));
            }
        }
        choice.put("finish_reason", toOpenAiFinishReason(response.stopReason()));
        root.set("usage", encodeOpenAiUsage(response.usage()));
        return root;
    }

    // ---------- IR 流式解码与编码 ----------

    @Override
    public String extractNativeFinishReason(JsonNode responseNode) {
        if (responseNode == null || !responseNode.isObject()) return null;
        String fr = responseNode.path("choices").path(0).path("finish_reason").asString("");
        return fr.isEmpty() ? null : fr;
    }

    @Override
    public String extractNativeStreamFinishReason(JsonNode eventNode) {
        return extractNativeFinishReason(eventNode);
    }

    @Override
    public String formatStopReason(StopReason stopReason) {
        return toOpenAiFinishReason(stopReason);
    }

    @Override
    public StreamDecoder newStreamDecoder(String externalModel) {
        return new OpenAiStreamDecoder(externalModel);
    }

    @Override
    public StreamEncoder newStreamEncoder(String externalModel) {
        return new OpenAiStreamEncoder(externalModel);
    }

    private final class OpenAiStreamDecoder implements StreamDecoder {
        private final String externalModel;
        private final Map<Integer, String> toolIds = new HashMap<>();
        private final Map<Integer, String> toolNames = new HashMap<>();
        private boolean started;
        private boolean finished;
        private boolean sawToolCalls;

        private OpenAiStreamDecoder(String externalModel) {
            this.externalModel = externalModel;
        }

        @Override
        public List<CanonicalStreamEvent> decode(JsonNode event) {
            List<CanonicalStreamEvent> out = new ArrayList<>();
            if (!started) {
                String id = event.path("id").asString("");
                if (id.isEmpty()) id = "chatcmpl-" + shortId();
                out.add(new CanonicalStreamEvent.MessageStart(id, externalModel));
                started = true;
            }

            JsonNode choice = event.path("choices").path(0);
            if (choice.isObject()) {
                JsonNode delta = choice.path("delta");
                if (delta.isObject()) {
                    String reasoning = delta.path("reasoning_content").asString("");
                    if (!reasoning.isEmpty()) {
                        out.add(new CanonicalStreamEvent.ReasoningDelta(reasoning));
                    }
                    String content = delta.path("content").asString("");
                    if (!content.isEmpty()) {
                        out.add(new CanonicalStreamEvent.TextDelta(content));
                    }
                    for (JsonNode tc : delta.path("tool_calls")) {
                        if (!tc.isObject()) continue;
                        sawToolCalls = true;
                        int index = tc.path("index").asInt(0);
                        String id = tc.path("id").asString("");
                        JsonNode fn = tc.path("function");
                        String name = fn.path("name").asString("");
                        if (!id.isEmpty()) toolIds.put(index, id);
                        if (!name.isEmpty()) toolNames.put(index, name);
                        if (!id.isEmpty() || !name.isEmpty()) {
                            String resolvedId = toolIds.computeIfAbsent(index, _ -> "call_" + shortId());
                            out.add(new CanonicalStreamEvent.ToolCallStart(index, resolvedId, toolNames.getOrDefault(index, "")));
                        }
                        if (fn.has("arguments") && fn.get("arguments").isString()) {
                            String argsDelta = fn.get("arguments").asString("");
                            if (!argsDelta.isEmpty()) {
                                String resolvedId = toolIds.computeIfAbsent(index, _ -> "call_" + shortId());
                                out.add(new CanonicalStreamEvent.ToolCallArgsDelta(
                                        index, resolvedId, toolNames.getOrDefault(index, ""), argsDelta));
                            }
                        }
                    }
                }
                String finishReason = choice.path("finish_reason").asString("");
                if (!finishReason.isEmpty() && !finished) {
                    finished = true;
                    out.add(new CanonicalStreamEvent.MessageEnd(mapOpenAiFinishReason(finishReason, sawToolCalls)));
                }
            }

            if (event.path("usage").isObject()) {
                out.add(new CanonicalStreamEvent.UsageDelta(readCanonicalUsage(event)));
            }
            return out;
        }

        @Override
        public List<CanonicalStreamEvent> finish() {
            if (finished) return List.of();
            finished = true;
            return List.of(new CanonicalStreamEvent.MessageEnd(sawToolCalls ? StopReason.TOOL_CALLS : StopReason.STOP));
        }
    }

    private static final class OpenAiStreamEncoder implements StreamEncoder {
        private final String externalModel;
        private final long created = Instant.now().getEpochSecond();
        private String id = "chatcmpl-" + shortId();
        private boolean roleSent;
        private boolean endSent;
        private boolean doneSent;
        private StopReason pendingStop = StopReason.STOP;
        private CanonicalUsage lastUsage;

        private OpenAiStreamEncoder(String externalModel) {
            this.externalModel = externalModel;
        }

        @Override
        public List<String> encode(CanonicalStreamEvent event) {
            List<String> frames = new ArrayList<>();
            switch (event) {
                case CanonicalStreamEvent.MessageStart start -> {
                    if (start.id() != null && !start.id().isEmpty()) this.id = start.id();
                }
                case CanonicalStreamEvent.ReasoningDelta delta -> {
                    if (!delta.text().isEmpty()) {
                        ObjectNode d = JsonNodeFactory.instance.objectNode();
                        attachRoleIfNeeded(d);
                        d.put("reasoning_content", delta.text());
                        frames.add(chunkFrame(d, null));
                    }
                }
                case CanonicalStreamEvent.TextDelta delta -> {
                    if (!delta.text().isEmpty()) {
                        ObjectNode d = JsonNodeFactory.instance.objectNode();
                        attachRoleIfNeeded(d);
                        d.put("content", delta.text());
                        frames.add(chunkFrame(d, null));
                    }
                }
                case CanonicalStreamEvent.ToolCallStart start -> {
                    ObjectNode d = JsonNodeFactory.instance.objectNode();
                    attachRoleIfNeeded(d);
                    ArrayNode arr = d.putArray("tool_calls");
                    ObjectNode tc = arr.addObject()
                            .put("index", start.index())
                            .put("id", start.id())
                            .put("type", "function");
                    tc.putObject("function").put("name", start.name()).put("arguments", "");
                    frames.add(chunkFrame(d, null));
                }
                case CanonicalStreamEvent.ToolCallArgsDelta delta -> {
                    ObjectNode d = JsonNodeFactory.instance.objectNode();
                    attachRoleIfNeeded(d);
                    ArrayNode arr = d.putArray("tool_calls");
                    ObjectNode tc = arr.addObject().put("index", delta.index());
                    tc.putObject("function").put("arguments", delta.argumentsDelta());
                    frames.add(chunkFrame(d, null));
                }
                case CanonicalStreamEvent.ToolCallComplete tc -> {
                    ObjectNode d = JsonNodeFactory.instance.objectNode();
                    attachRoleIfNeeded(d);
                    ArrayNode arr = d.putArray("tool_calls");
                    ObjectNode item = arr.addObject()
                            .put("index", tc.index())
                            .put("id", tc.id())
                            .put("type", "function");
                    item.putObject("function")
                            .put("name", tc.name())
                            .put("arguments", stringifyArguments(tc.arguments()));
                    frames.add(chunkFrame(d, null));
                }
                case CanonicalStreamEvent.UsageDelta usage -> this.lastUsage = usage.usage();
                case CanonicalStreamEvent.MessageEnd end -> {
                    this.pendingStop = end.stopReason();
                    if (!endSent) {
                        endSent = true;
                        frames.add(chunkFrame(JsonNodeFactory.instance.objectNode(), toOpenAiFinishReason(pendingStop)));
                    }
                }
            }
            return frames;
        }

        @Override
        public List<String> finish() {
            if (doneSent) return List.of();
            List<String> frames = new ArrayList<>();
            if (!endSent) {
                endSent = true;
                frames.add(chunkFrame(JsonNodeFactory.instance.objectNode(), toOpenAiFinishReason(pendingStop)));
            }
            if (lastUsage != null) {
                ObjectNode usageChunk = baseChunk();
                usageChunk.putArray("choices");
                usageChunk.set("usage", encodeOpenAiUsage(lastUsage));
                frames.add("data: " + usageChunk + "\n\n");
            }
            doneSent = true;
            frames.add("data: [DONE]\n\n");
            return frames;
        }

        private void attachRoleIfNeeded(ObjectNode delta) {
            if (!roleSent) {
                roleSent = true;
                delta.put("role", "assistant");
            }
        }

        private ObjectNode baseChunk() {
            return JsonNodeFactory.instance.objectNode()
                    .put("id", id)
                    .put("object", "chat.completion.chunk")
                    .put("created", created)
                    .put("model", externalModel);
        }

        private String chunkFrame(ObjectNode delta, String finishReason) {
            ObjectNode root = baseChunk();
            ObjectNode choice = root.putArray("choices").addObject().put("index", 0);
            choice.set("delta", delta);
            if (finishReason == null) choice.putNull("finish_reason");
            else choice.put("finish_reason", finishReason);
            return "data: " + root + "\n\n";
        }
    }

    // ---------- 辅助方法 ----------

    private static void encodeUserMessage(ArrayNode messagesArr, CanonicalMessage msg) {
        List<ContentPart> regular = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            if (part instanceof ContentPart.ToolResultPart tr) {
                ObjectNode tm = messagesArr.addObject().put("role", "tool");
                if (tr.toolCallId() != null) tm.put("tool_call_id", tr.toolCallId());
                if (tr.name() != null && !tr.name().isEmpty()) tm.put("name", tr.name());
                tm.put("content", tr.content());
            } else {
                regular.add(part);
            }
        }
        if (regular.isEmpty()) return;
        if (regular.size() == 1 && regular.getFirst() instanceof ContentPart.TextPart(String text)) {
            messagesArr.addObject().put("role", "user").put("content", text);
            return;
        }
        ObjectNode userMsg = messagesArr.addObject().put("role", "user");
        ArrayNode contentArr = userMsg.putArray("content");
        for (ContentPart part : regular) {
            switch (part) {
                case ContentPart.TextPart t -> contentArr.addObject().put("type", "text").put("text", t.text());
                case ContentPart.ImagePart img -> {
                    String url = img.resolveUrl();
                    if (url != null && !url.isEmpty()) {
                        contentArr.addObject().put("type", "image_url").putObject("image_url").put("url", url);
                    }
                }
                default -> {}
            }
        }
    }

    private static void encodeAssistantMessage(ArrayNode messagesArr, CanonicalMessage msg) {
        StringBuilder text = new StringBuilder();
        List<ContentPart.ToolCallPart> toolCalls = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            switch (part) {
                case ContentPart.TextPart t -> text.append(t.text());
                case ContentPart.ToolCallPart tc -> toolCalls.add(tc);
                default -> {} // 历史推理文本不回传给上游，符合 DeepSeek / OpenAI 规范
            }
        }
        ObjectNode am = messagesArr.addObject().put("role", "assistant");
        if (text.isEmpty() && !toolCalls.isEmpty()) {
            am.putNull("content");
        } else {
            am.put("content", text.toString());
        }
        if (!toolCalls.isEmpty()) {
            ArrayNode tcArr = am.putArray("tool_calls");
            for (ContentPart.ToolCallPart tc : toolCalls) {
                ObjectNode tcNode = tcArr.addObject()
                        .put("id", tc.id() != null && !tc.id().isEmpty() ? tc.id() : "call_" + shortId())
                        .put("type", "function");
                tcNode.putObject("function")
                        .put("name", tc.name())
                        .put("arguments", stringifyArguments(tc.arguments()));
            }
        }
    }

    private static List<ContentPart> decodeUserContent(JsonNode content) {
        List<ContentPart> parts = new ArrayList<>();
        if (content == null || content.isNull()) return parts;
        if (content.isString()) {
            parts.add(new ContentPart.TextPart(content.asString("")));
            return parts;
        }
        if (content.isArray()) {
            for (JsonNode block : content) {
                String type = block.path("type").asString("");
                if ("text".equals(type)) {
                    parts.add(new ContentPart.TextPart(block.path("text").asString("")));
                } else if ("image_url".equals(type)) {
                    JsonNode img = block.path("image_url");
                    String url = img.isString() ? img.asString("") : img.path("url").asString("");
                    if (!url.isEmpty()) parts.add(parseImageUrl(url));
                }
            }
        }
        return parts;
    }

    private static ContentPart.ImagePart parseImageUrl(String url) {
        if (url.startsWith("data:")) {
            int comma = url.indexOf(',');
            int semi = url.indexOf(";base64,");
            if (semi > 5 && comma == semi + 7) {
                String mime = url.substring(5, semi);
                String data = url.substring(comma + 1);
                return new ContentPart.ImagePart(mime, data, null);
            }
        }
        return new ContentPart.ImagePart(null, null, url);
    }

    private static String extractTextContent(JsonNode content) {
        if (content == null || content.isNull()) return "";
        if (content.isString()) return content.asString("");
        if (content.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode block : content) {
                String text = block.isString() ? block.asString("") : block.path("text").asString("");
                if (!text.isEmpty()) {
                    if (!sb.isEmpty()) sb.append('\n');
                    sb.append(text);
                }
            }
            return sb.toString();
        }
        return content.toString();
    }

    private static CanonicalToolChoice decodeToolChoice(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isString()) {
            return switch (node.asString("")) {
                case "none" -> CanonicalToolChoice.none();
                case "required" -> CanonicalToolChoice.required();
                case "auto" -> CanonicalToolChoice.auto();
                default -> null;
            };
        }
        if (node.isObject() && "function".equals(node.path("type").asString(""))) {
            String name = node.path("function").path("name").asString("");
            if (!name.isEmpty()) return CanonicalToolChoice.specific(name);
        }
        return null;
    }

    protected static JsonNode parseArgumentsJson(String raw) {
        if (raw == null || raw.isBlank()) return JsonNodeFactory.instance.objectNode();
        try {
            JsonNode parsed = JSON.readTree(raw);
            return parsed.isObject() ? parsed : JsonNodeFactory.instance.objectNode().set("value", parsed);
        } catch (JacksonException e) {
            return JsonNodeFactory.instance.objectNode().put("_raw", raw);
        }
    }

    protected static String stringifyArguments(JsonNode args) {
        if (args == null || args.isNull()) return "{}";
        if (args.isString()) return args.asString();
        return args.toString();
    }

    protected static StopReason mapOpenAiFinishReason(String reason, boolean hasTools) {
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

    protected static String toOpenAiFinishReason(StopReason reason) {
        return switch (reason == null ? StopReason.STOP : reason) {
            case STOP, OTHER -> "stop";
            case LENGTH -> "length";
            case TOOL_CALLS -> "tool_calls";
            case CONTENT_FILTER -> "content_filter";
        };
    }

    protected static ObjectNode encodeOpenAiUsage(CanonicalUsage usage) {
        CanonicalUsage u = usage == null ? CanonicalUsage.EMPTY : usage;
        ObjectNode node = JsonNodeFactory.instance.objectNode()
                .put("prompt_tokens", u.totalPromptTokens())
                .put("completion_tokens", u.outputTokens())
                .put("total_tokens", u.totalTokens());
        if (u.cacheReadTokens() > 0 || u.cacheWriteTokens() > 0) {
            ObjectNode pd = node.putObject("prompt_tokens_details");
            pd.put("cached_tokens", u.cacheReadTokens());
            if (u.cacheWriteTokens() > 0) pd.put("cache_write_tokens", u.cacheWriteTokens());
        }
        if (u.reasoningTokens() > 0) {
            node.putObject("completion_tokens_details").put("reasoning_tokens", u.reasoningTokens());
        }
        return node;
    }

    protected static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
