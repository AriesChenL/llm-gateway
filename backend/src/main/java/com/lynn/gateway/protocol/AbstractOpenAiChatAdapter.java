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
import java.util.TreeSet;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * OpenAI Chat Completions 线格式公共基类，供各家 OpenAI 兼容厂商的适配器复用消息编解码、工具调用、流式 SSE 与推理字段（{@code reasoning_content}）适配逻辑。
 */
public abstract class AbstractOpenAiChatAdapter implements ProtocolAdapter {
    protected static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Set<String> HANDLED_REQUEST_KEYS = Set.of(
            "model", "stream", "stream_options", "messages", "tools", "tool_choice",
            "temperature", "top_p", "max_tokens", "max_completion_tokens", "stop",
            "response_format", "reasoning_effort", "parallel_tool_calls");

    /** 仅属于 OpenAI Responses API 的字段，跨协议路由到 Chat Completions 时不直接透传。 */
    private static final Set<String> RESPONSES_ONLY_KEYS = Set.of(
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
        // 智谱、Kimi 的部分响应把缓存命中放在 usage 顶层
        usage.cacheRead = details.path("cached_tokens").asLong(u.path("cached_tokens").asLong(0));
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
    public String upstreamErrorBody(int status, String message) {
        return openAiErrorBody(status, message);
    }

    static String openAiErrorBody(int status, String message) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ObjectNode error = root.putObject("error").put("type", ProtocolAdapter.errorType(status)).put("message", message);
        if (ProtocolAdapter.isContextOverflow(message)) error.put("code", "context_length_exceeded");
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
                    messages.add(new CanonicalMessage(CanonicalMessage.Role.TOOL, List.of(new ContentPart.ToolResultPart(
                            toolCallId, name.isEmpty() ? null : name, decodeUserContent(m.get("content")), false))));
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
                temperature, topP, maxTokens, stopSequences, extraParams, decodeOptions(body));
    }

    private static CanonicalRequest.Options decodeOptions(ObjectNode body) {
        JsonNode format = body.path("response_format");
        CanonicalRequest.ResponseFormat responseFormat = switch (format.path("type").asString("")) {
            case "json_schema" -> {
                JsonNode js = format.path("json_schema");
                yield new CanonicalRequest.ResponseFormat(js.path("name").asString("response"), js.get("schema"),
                        js.path("strict").isBoolean() ? js.get("strict").asBoolean() : null);
            }
            case "json_object" -> new CanonicalRequest.ResponseFormat(null, null, null);
            default -> null;
        };
        String effort = body.path("reasoning_effort").asString("");
        JsonNode parallel = body.path("parallel_tool_calls");
        return new CanonicalRequest.Options(responseFormat, effort.isEmpty() ? null : effort,
                parallel.isBoolean() ? parallel.asBoolean() : null);
    }

    // ---------- IR 编码：CanonicalRequest → OpenAI Chat Completions 请求 ----------

    @Override
    public ObjectNode encodeRequest(CanonicalRequest request) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> e : request.extraParams().entrySet()) {
            String key = e.getKey();
            JsonNode val = e.getValue();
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

        boolean withReasoning = echoesReasoning(request);
        List<ContentPart> toolMedia = new ArrayList<>();
        for (CanonicalMessage msg : request.messages()) {
            List<ContentPart> regular = new ArrayList<>();
            for (ContentPart part : msg.parts()) {
                if (part instanceof ContentPart.ToolResultPart tr) {
                    ObjectNode tm = messagesArr.addObject().put("role", "tool")
                            .put("tool_call_id", ToolCallIds.forUpstream(tr.toolCallId()));
                    if (tr.name() != null && !tr.name().isEmpty()) tm.put("name", tr.name());
                    tm.put("content", tr.text().isEmpty() && !tr.media().isEmpty() ? "(see the attached content below)" : tr.text());
                    toolMedia.addAll(tr.media());
                } else {
                    regular.add(part);
                }
            }
            if (regular.isEmpty() && msg.role() != CanonicalMessage.Role.ASSISTANT) continue;
            switch (msg.role()) {
                case SYSTEM -> {
                    addUserMessage(messagesArr, takeAll(toolMedia));
                    messagesArr.addObject().put("role", "system").put("content", msg.joinedText());
                }
                case ASSISTANT -> {
                    addUserMessage(messagesArr, takeAll(toolMedia));
                    encodeAssistantMessage(messagesArr, msg, withReasoning);
                }
                default -> {
                    // tool 消息只能放文本，工具返回的图片与文件并入紧随其后的 user 消息
                    List<ContentPart> content = takeAll(toolMedia);
                    content.addAll(regular);
                    addUserMessage(messagesArr, content);
                }
            }
        }
        addUserMessage(messagesArr, takeAll(toolMedia));

        if (request.temperature() != null) body.put("temperature", request.temperature());
        if (request.topP() != null) body.put("top_p", request.topP());
        if (request.maxTokens() != null) body.put(maxTokensField(request.model()), request.maxTokens());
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

        applyOptions(body, request);
        prepare(body, request.stream());
        return body;
    }

    /** 历史里的思考过程要不要随 assistant 消息一起发回上游。 */
    protected boolean echoesReasoning(CanonicalRequest request) {
        return false;
    }

    /** 需要回传思考、但客户端没带回来时填的内容。 */
    protected String missingReasoning() {
        return "";
    }

    protected String maxTokensField(String model) {
        return "max_tokens";
    }

    /** 写入结构化输出、推理强度等可选能力；各家写法不同的由子类覆盖。 */
    protected void applyOptions(ObjectNode body, CanonicalRequest request) {
        CanonicalRequest.Options options = request.options();
        CanonicalRequest.ResponseFormat format = options.responseFormat();
        if (format != null && format.schema() != null) {
            ObjectNode schema = body.putObject("response_format").put("type", "json_schema").putObject("json_schema")
                    .put("name", format.name() == null || format.name().isEmpty() ? "response" : format.name());
            schema.set("schema", format.schema());
            if (format.strict() != null) schema.put("strict", format.strict());
        } else if (format != null) {
            body.putObject("response_format").put("type", "json_object");
        }
        if (options.reasoningEffort() != null) body.put("reasoning_effort", options.reasoningEffort());
        if (options.parallelToolCalls() != null && !request.tools().isEmpty()) {
            body.put("parallel_tool_calls", options.parallelToolCalls());
        }
    }

    /** 只支持 json_object 的上游：把 schema 写进系统提示，尽量让输出仍符合要求。 */
    protected static void applyJsonObjectOnly(ObjectNode body, CanonicalRequest request) {
        CanonicalRequest.ResponseFormat format = request.options().responseFormat();
        if (format == null) return;
        body.putObject("response_format").put("type", "json_object");
        ((ArrayNode) body.get("messages")).insertObject(0).put("role", "system").put("content", jsonInstruction(format));
    }

    static String jsonInstruction(CanonicalRequest.ResponseFormat format) {
        String base = "Respond with a single valid JSON object and nothing else.";
        return format.schema() == null ? base : base + " It must conform to this JSON Schema:\n" + format.schema();
    }

    private static List<ContentPart> takeAll(List<ContentPart> parts) {
        List<ContentPart> taken = new ArrayList<>(parts);
        parts.clear();
        return taken;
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
        private int lastToolIndex;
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
                        String id = tc.path("id").asString("");
                        int index = toolIndex(tc, id);
                        JsonNode fn = tc.path("function");
                        String name = fn.path("name").asString("");
                        if (!id.isEmpty()) toolIds.putIfAbsent(index, id);
                        // 有的上游每帧都重复带 id 和 name，只在第一次出现时开始一个新调用
                        if (!name.isEmpty() && toolNames.putIfAbsent(index, name) == null) {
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

        /** 少数兼容上游不带 index：id 变了就是下一个调用。 */
        private int toolIndex(JsonNode tc, String id) {
            if (tc.path("index").isNumber()) return lastToolIndex = tc.get("index").asInt();
            if (!id.isEmpty() && !id.equals(toolIds.get(lastToolIndex)) && !toolIds.isEmpty()) lastToolIndex++;
            return lastToolIndex;
        }
    }

    private static final class OpenAiStreamEncoder implements StreamEncoder {
        private final String externalModel;
        private final long created = Instant.now().getEpochSecond();
        private String id = "chatcmpl-" + shortId();
        /** 已开始但还没收到任何参数的工具调用；结束时补 {}，否则客户端解析空字符串会报错。 */
        private final Set<Integer> toolsWithoutArgs = new TreeSet<>();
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
                    toolsWithoutArgs.add(start.index());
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
                    toolsWithoutArgs.remove(delta.index());
                    frames.add(argumentsFrame(delta.index(), delta.argumentsDelta()));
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
                    if (!endSent) end(frames);
                }
            }
            return frames;
        }

        @Override
        public List<String> finish() {
            if (doneSent) return List.of();
            List<String> frames = new ArrayList<>();
            if (!endSent) end(frames);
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

        private void end(List<String> frames) {
            endSent = true;
            for (int index : toolsWithoutArgs) frames.add(argumentsFrame(index, "{}"));
            frames.add(chunkFrame(JsonNodeFactory.instance.objectNode(), toOpenAiFinishReason(pendingStop)));
        }

        private String argumentsFrame(int index, String arguments) {
            ObjectNode d = JsonNodeFactory.instance.objectNode();
            attachRoleIfNeeded(d);
            d.putArray("tool_calls").addObject().put("index", index).putObject("function").put("arguments", arguments);
            return chunkFrame(d, null);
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

    private void addUserMessage(ArrayNode messagesArr, List<ContentPart> parts) {
        if (parts.isEmpty()) return;
        if (parts.size() == 1 && parts.getFirst() instanceof ContentPart.TextPart(String text)) {
            messagesArr.addObject().put("role", "user").put("content", text);
            return;
        }
        ArrayNode contentArr = messagesArr.addObject().put("role", "user").putArray("content");
        for (ContentPart part : parts) {
            switch (part) {
                case ContentPart.TextPart t -> contentArr.addObject().put("type", "text").put("text", t.text());
                case ContentPart.ImagePart img -> {
                    String url = img.resolveUrl();
                    if (url != null) contentArr.addObject().put("type", "image_url").putObject("image_url").put("url", url);
                }
                case ContentPart.FilePart file -> encodeFile(contentArr.addObject().put("type", "file").putObject("file"), file);
                default -> {}
            }
        }
    }

    protected void encodeFile(ObjectNode target, ContentPart.FilePart file) {
        if (file.base64Data() == null) throw MediaParts.unsupported("files given by URL");
        target.put("filename", file.filename() != null ? file.filename() : "file.pdf").put("file_data", file.dataUri());
    }

    private void encodeAssistantMessage(ArrayNode messagesArr, CanonicalMessage msg, boolean withReasoning) {
        StringBuilder text = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        List<ContentPart.ToolCallPart> toolCalls = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            switch (part) {
                case ContentPart.TextPart t -> text.append(t.text());
                case ContentPart.ToolCallPart tc -> toolCalls.add(tc);
                case ContentPart.ReasoningPart rp -> reasoning.append(rp.text());
                default -> {}
            }
        }
        ObjectNode am = messagesArr.addObject().put("role", "assistant");
        if (text.isEmpty() && !toolCalls.isEmpty()) {
            am.putNull("content");
        } else {
            am.put("content", text.toString());
        }
        if (withReasoning) am.put("reasoning_content", reasoning.isEmpty() ? missingReasoning() : reasoning.toString());
        if (!toolCalls.isEmpty()) {
            ArrayNode tcArr = am.putArray("tool_calls");
            for (ContentPart.ToolCallPart tc : toolCalls) {
                ObjectNode tcNode = tcArr.addObject()
                        .put("id", ToolCallIds.forUpstream(tc.id()))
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
                switch (block.path("type").asString("")) {
                    case "text" -> parts.add(new ContentPart.TextPart(block.path("text").asString("")));
                    case "image_url" -> {
                        JsonNode img = block.path("image_url");
                        String url = img.isString() ? img.asString("") : img.path("url").asString("");
                        if (!url.isEmpty()) parts.add(MediaParts.image(url));
                    }
                    case "file" -> {
                        JsonNode file = block.path("file");
                        parts.add(MediaParts.file(file.path("file_data").asString(""), file.path("file_url").asString(""),
                                file.path("filename").asString(null)));
                    }
                    case "input_audio" -> throw MediaParts.unsupported("audio input");
                    default -> {}
                }
            }
        }
        return parts;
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
