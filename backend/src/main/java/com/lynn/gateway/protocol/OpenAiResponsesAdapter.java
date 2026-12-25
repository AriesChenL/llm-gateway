package com.lynn.gateway.protocol;

import com.lynn.gateway.common.Hashing;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * OpenAI Responses API 原生协议适配器（{@code POST /v1/responses}，协议标识 {@code openai_responses}）。
 *
 * <p>完整支持入口端与上游端双端打通：
 * <ul>
 *   <li>同协议直通（{@code /v1/responses} → {@code openai_responses}）：零损耗透传 {@code previous_response_id}、
 *       内置工具、{@code reasoning} 等高级字段，仅替换上游模型名并精准提取 {@code input_tokens} / {@code output_tokens} /
 *       {@code input_tokens_details.cached_tokens} 用于计费与 Trace</li>
 *   <li>跨协议双向 IR 适配：支持 {@code /v1/responses} ↔ OpenAI Chat / Anthropic / Gemini / DeepSeek / GLM
 *       以及 {@code /v1/chat/completions}、{@code /v1/messages} → {@code openai_responses} 上游</li>
 * </ul>
 */
@Component
public class OpenAiResponsesAdapter implements ProtocolAdapter {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** 允许在 IR extraParams 中向 Responses 上游透传的扩展键。 */
    private static final Set<String> RESPONSES_EXTRA_KEYS = Set.of(
            "truncation", "store", "metadata", "include", "service_tier", "max_tool_calls", "user", "prompt_cache_key",
            "safety_identifier", "top_logprobs");

    @Override
    public Protocol protocol() {
        return Protocol.OPENAI_RESPONSES;
    }

    @Override
    public boolean supportsIngress() {
        return true;
    }

    @Override
    public ObjectNode buildPlaygroundRequest(CanonicalRequest request, boolean enablePromptCaching) {
        ObjectNode body = encodeRequest(request);
        body.put("stream", request.stream());
        return body;
    }

    @Override
    public String extractNativeFinishReason(JsonNode responseNode) {
        if (responseNode == null || !responseNode.isObject()) return null;
        String status = responseNode.path("status").asString("");
        return status.isEmpty() ? null : status;
    }

    @Override
    public String extractNativeStreamFinishReason(JsonNode eventNode) {
        if (eventNode == null || !eventNode.isObject()) return null;
        String type = eventNode.path("type").asString("");
        if ("response.completed".equals(type) || "response.incomplete".equals(type) || "response.failed".equals(type)) {
            String status = eventNode.path("response").path("status").asString("");
            return status.isEmpty() ? null : status;
        }
        return null;
    }

    @Override
    public String formatStopReason(StopReason stopReason) {
        return toResponsesStatus(stopReason == null ? StopReason.STOP : stopReason);
    }

    @Override
    public String path() {
        return "/v1/responses";
    }

    @Override
    public String clientKey(HttpServletRequest request) {
        return ProtocolAdapter.bearerToken(request);
    }

    @Override
    public ObjectNode probeBody(String upstreamModel) {
        return JsonNodeFactory.instance.objectNode()
                .put("model", upstreamModel)
                .put("input", "ping")
                .put("max_output_tokens", 16);
    }

    @Override
    public void applyUpstreamHeaders(HttpRequest.Builder upstream, String upstreamKey, HttpServletRequest client) {
        upstream.header("Authorization", "Bearer " + upstreamKey);
    }

    /**
     * 用于会话亲和路由的稳定前缀：由 {@code instructions} + 开头 system/developer 条目 + 第一条非系统 input 条目组成，
     * 使多轮无状态对话固定路由至同一渠道以最大化上游 Prompt Cache 命中。
     */
    @Override
    public String conversationPrefix(ObjectNode body) {
        StringBuilder sb = new StringBuilder();
        JsonNode instructions = body.get("instructions");
        if (instructions != null && !instructions.isNull()) {
            sb.append(instructions);
        }
        JsonNode input = body.get("input");
        if (input != null && !input.isNull()) {
            if (input.isString()) {
                sb.append(input.asString(""));
            } else if (input.isArray()) {
                for (JsonNode item : input) {
                    sb.append(item);
                    String type = item.path("type").asString("");
                    String role = item.path("role").asString("");
                    boolean isSystem = (type.isEmpty() || "message".equals(type))
                            && ("system".equals(role) || "developer".equals(role));
                    if (!isSystem) break;
                }
            } else {
                sb.append(input);
            }
        }
        return sb.toString();
    }

    /**
     * 解析非流式顶层 {@code usage} 或流式 {@code response.completed} / {@code response.incomplete} 内的
     * {@code response.usage}；{@code input_tokens} 包含缓存读，扣减后为未命中缓存的输入 token。
     */
    @Override
    public void readUsage(JsonNode node, Usage usage) {
        JsonNode u = extractUsageNode(node);
        if (u == null) return;
        JsonNode inDetails = u.path("input_tokens_details");
        usage.cacheRead = Math.max(0, inDetails.path("cached_tokens").asLong(0));
        usage.cacheWrite = Math.max(0, inDetails.path("cache_write_tokens").asLong(0));
        usage.input = Math.max(0, u.path("input_tokens").asLong(0) - usage.cacheRead - usage.cacheWrite);
        usage.output = Math.max(0, u.path("output_tokens").asLong(0));
    }

    /** 读取完整统一用量（含 {@code output_tokens_details.reasoning_tokens}）。 */
    protected CanonicalUsage readCanonicalUsage(JsonNode node) {
        JsonNode u = extractUsageNode(node);
        if (u == null) return CanonicalUsage.EMPTY;
        Usage usage = new Usage();
        readUsage(node, usage);
        long reasoning = Math.max(0, u.path("output_tokens_details").path("reasoning_tokens").asLong(0));
        return CanonicalUsage.from(usage, reasoning);
    }

    private static JsonNode extractUsageNode(JsonNode node) {
        if (node == null || node.isNull()) return null;
        JsonNode nested = node.path("response").path("usage");
        if (nested.isObject()) return nested;
        JsonNode top = node.path("usage");
        return top.isObject() ? top : null;
    }

    @Override
    public String errorBody(String type, String message) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.putObject("error").put("type", type).put("message", message);
        return root.toString();
    }

    @Override
    public String upstreamErrorBody(int status, String message) {
        return AbstractOpenAiChatAdapter.openAiErrorBody(status, message);
    }

    @Override
    public String streamErrorFrame(String type, String message) {
        ObjectNode event = JsonNodeFactory.instance.objectNode()
                .put("type", "error").put("code", type).put("message", message);
        event.putNull("param");
        return "event: error\ndata: " + event + "\n\n";
    }

    @Override
    public String extractErrorMessage(byte[] body) {
        if (body == null || body.length == 0) return "upstream returned an error";
        String raw = new String(body, StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) return "upstream returned an error";
        try {
            JsonNode root = JSON.readTree(raw);
            JsonNode err = root.path("error");
            if (!err.isObject()) err = root.path("response").path("error");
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
        } catch (JacksonException ignored) {
            // 非 JSON 错误体按原文返回
        }
        return raw;
    }

    // ---------- IR 解码：OpenAI Responses 请求 → CanonicalRequest ----------

    @Override
    public CanonicalRequest decodeRequest(ObjectNode body, String upstreamModel, boolean stream) {
        // 历史存在 OpenAI 服务端，别的上游拿不到；丢掉它模型会在没有上文的情况下作答
        for (String key : List.of("previous_response_id", "conversation", "prompt")) {
            if (!body.path(key).isMissingNode() && !body.path(key).isNull()) {
                throw MediaParts.unsupported(key + " (send the full input instead)");
            }
        }
        List<CanonicalMessage> systemMessages = new ArrayList<>();
        List<CanonicalMessage> messages = new ArrayList<>();

        JsonNode instructionsNode = body.get("instructions");
        String instructions = extractTextContent(instructionsNode);
        if (!instructions.isEmpty()) {
            systemMessages.add(new CanonicalMessage(CanonicalMessage.Role.SYSTEM,
                    List.of(new ContentPart.TextPart(instructions))));
        }

        JsonNode inputNode = body.get("input");
        if (inputNode != null && !inputNode.isNull()) {
            if (inputNode.isString()) {
                messages.add(new CanonicalMessage(CanonicalMessage.Role.USER,
                        List.of(new ContentPart.TextPart(inputNode.asString("")))));
            } else if (inputNode.isArray()) {
                for (JsonNode item : inputNode) {
                    decodeInputItem(item, systemMessages, messages);
                }
            }
        }

        List<CanonicalTool> tools = new ArrayList<>();
        boolean builtInOnly = false;
        for (JsonNode t : body.path("tools")) {
            int before = tools.size();
            decodeTool(t, null, tools);
            builtInOnly |= tools.size() == before;
        }
        if (tools.isEmpty() && builtInOnly) throw MediaParts.unsupported("built-in tools");

        CanonicalToolChoice toolChoice = decodeToolChoice(body.get("tool_choice"));
        Double temperature = body.path("temperature").isNumber() ? body.get("temperature").asDouble() : null;
        Double topP = body.path("top_p").isNumber() ? body.get("top_p").asDouble() : null;
        Integer maxOutputTokens = body.path("max_output_tokens").isNumber()
                ? body.get("max_output_tokens").asInt() : null;

        Map<String, JsonNode> extraParams = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> e : body.properties()) {
            if (RESPONSES_EXTRA_KEYS.contains(e.getKey()) && !e.getValue().isNull()) {
                extraParams.put(e.getKey(), e.getValue());
            }
        }

        return new CanonicalRequest(upstreamModel, stream, systemMessages, messages, tools, toolChoice,
                temperature, topP, maxOutputTokens, List.of(), extraParams, decodeOptions(body));
    }

    private static CanonicalRequest.Options decodeOptions(ObjectNode body) {
        JsonNode format = body.path("text").path("format");
        CanonicalRequest.ResponseFormat responseFormat = switch (format.path("type").asString("")) {
            case "json_schema" -> new CanonicalRequest.ResponseFormat(format.path("name").asString("response"),
                    format.get("schema"), format.path("strict").isBoolean() ? format.get("strict").asBoolean() : null);
            case "json_object" -> new CanonicalRequest.ResponseFormat(null, null, null);
            default -> null;
        };
        String effort = body.path("reasoning").path("effort").asString("");
        JsonNode parallel = body.path("parallel_tool_calls");
        return new CanonicalRequest.Options(responseFormat, effort.isEmpty() ? null : effort,
                parallel.isBoolean() ? parallel.asBoolean() : null);
    }

    /** 其他协议只有普通函数：命名空间展平成带前缀的函数名，自由文本工具改写成单个字符串参数，返回时再还原。 */
    private static void decodeTool(JsonNode t, String namespace, List<CanonicalTool> tools) {
        String type = t.path("type").asString("function");
        // Responses API 为扁平格式 {type:"function", name, ...}，同时兼容嵌套 function
        JsonNode fn = t.path("function").isObject() ? t.path("function") : t;
        String name = fn.path("name").asString("");
        String description = fn.path("description").asString("");
        switch (type) {
            case "function" -> {
                if (name.isEmpty()) return;
                tools.add(new CanonicalTool(flatName(namespace, name), description, fn.get("parameters"),
                        namespace == null ? null : new CanonicalTool.Origin(false, namespace, name)));
            }
            case "custom" -> {
                if (name.isEmpty()) return;
                String grammar = t.path("format").path("definition").asString("");
                ObjectNode schema = JsonNodeFactory.instance.objectNode().put("type", "object");
                schema.putObject("properties").putObject("input").put("type", "string")
                        .put("description", grammar.isEmpty() ? "The raw text input of the tool."
                                : "The raw text input of the tool. It must match this grammar:\n" + grammar);
                schema.putArray("required").add("input");
                tools.add(new CanonicalTool(flatName(namespace, name), description, schema,
                        new CanonicalTool.Origin(true, namespace, name)));
            }
            case "namespace" -> {
                for (JsonNode nested : t.path("tools")) decodeTool(nested, name, tools);
            }
            default -> {
                // web_search 等内置工具只有 OpenAI 服务端能执行；与函数一起声明时忽略，由模型改用其他工具
            }
        }
    }

    private static String flatName(String namespace, String name) {
        if (namespace == null || namespace.isEmpty()) return name;
        String flat = namespace + "__" + name;
        return flat.length() <= 64 ? flat : flat.substring(0, 51) + "_" + Hashing.sha256Hex(flat).substring(0, 12);
    }

    // ---------- IR 编码：CanonicalRequest → OpenAI Responses 请求 ----------

    @Override
    public ObjectNode encodeRequest(CanonicalRequest request) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("model", request.model());
        if (request.stream()) {
            body.put("stream", true);
        }

        String instructions = request.joinedSystemText();
        if (!instructions.isEmpty()) {
            body.put("instructions", instructions);
        }

        ArrayNode inputArr = body.putArray("input");
        for (CanonicalMessage msg : request.messages()) {
            switch (msg.role()) {
                case SYSTEM -> {
                    String text = msg.joinedText();
                    if (!text.isEmpty()) {
                        inputArr.addObject().put("type", "message").put("role", "system").put("content", text);
                    }
                }
                case USER -> encodeUserInputItems(inputArr, msg);
                case ASSISTANT -> encodeAssistantInputItems(inputArr, msg);
                case TOOL -> {
                    for (ContentPart part : msg.parts()) {
                        if (part instanceof ContentPart.ToolResultPart tr) {
                            encodeFunctionCallOutput(inputArr, tr);
                        }
                    }
                }
            }
        }
        if (inputArr.isEmpty()) {
            inputArr.addObject().put("type", "message").put("role", "user").put("content", "");
        }

        if (request.temperature() != null) body.put("temperature", request.temperature());
        if (request.topP() != null) body.put("top_p", request.topP());
        if (request.maxTokens() != null) body.put("max_output_tokens", request.maxTokens());

        if (!request.tools().isEmpty()) {
            ArrayNode toolsArr = body.putArray("tools");
            for (CanonicalTool t : request.tools()) {
                ObjectNode toolObj = toolsArr.addObject()
                        .put("type", "function")
                        .put("name", t.name());
                if (t.description() != null && !t.description().isEmpty()) {
                    toolObj.put("description", t.description());
                }
                if (t.parametersSchema() != null && !t.parametersSchema().isNull()) {
                    toolObj.set("parameters", t.parametersSchema());
                } else {
                    toolObj.putObject("parameters").put("type", "object").putObject("properties");
                }
            }
        }

        if (request.toolChoice() != null) {
            switch (request.toolChoice().mode()) {
                case AUTO -> body.put("tool_choice", "auto");
                case NONE -> body.put("tool_choice", "none");
                case REQUIRED -> body.put("tool_choice", "required");
                case SPECIFIC -> body.putObject("tool_choice")
                        .put("type", "function")
                        .put("name", request.toolChoice().toolName());
            }
        }

        CanonicalRequest.Options options = request.options();
        if (options.reasoningEffort() != null) {
            body.putObject("reasoning").put("effort", options.reasoningEffort());
        }
        if (options.responseFormat() != null) {
            CanonicalRequest.ResponseFormat requested = options.responseFormat();
            ObjectNode format = body.putObject("text").putObject("format");
            if (requested.schema() == null) {
                format.put("type", "json_object");
            } else {
                format.put("type", "json_schema").put("name", requested.name() == null ? "response" : requested.name());
                format.set("schema", requested.schema());
                if (requested.strict() != null) format.put("strict", requested.strict());
            }
        }
        if (options.parallelToolCalls() != null && !request.tools().isEmpty()) {
            body.put("parallel_tool_calls", options.parallelToolCalls());
        }

        for (Map.Entry<String, JsonNode> e : request.extraParams().entrySet()) {
            if (RESPONSES_EXTRA_KEYS.contains(e.getKey()) && e.getValue() != null && !e.getValue().isNull()) {
                body.set(e.getKey(), e.getValue());
            }
        }

        return body;
    }

    // ---------- IR 解码：OpenAI Responses 非流式响应 → CanonicalResponse ----------

    @Override
    public CanonicalResponse decodeResponse(JsonNode node, String externalModel) {
        String id = node.path("id").asString("");
        if (id.isEmpty()) id = "resp_" + shortId();

        List<ContentPart> parts = new ArrayList<>();
        boolean hasText = false;
        boolean hasToolCalls = false;

        for (JsonNode item : node.path("output")) {
            if (!item.isObject()) continue;
            String type = item.path("type").asString("");
            switch (type) {
                case "reasoning" -> {
                    String reasoningText = extractReasoningItemText(item);
                    if (!reasoningText.isEmpty()) {
                        parts.add(new ContentPart.ReasoningPart(reasoningText));
                    }
                }
                case "message" -> {
                    for (JsonNode c : item.path("content")) {
                        if (!c.isObject()) continue;
                        String cType = c.path("type").asString("");
                        if ("output_text".equals(cType) || "text".equals(cType)) {
                            String text = c.path("text").asString("");
                            if (!text.isEmpty()) {
                                hasText = true;
                                parts.add(new ContentPart.TextPart(text));
                            }
                        } else if ("refusal".equals(cType)) {
                            String refusal = c.path("refusal").asString("");
                            if (!refusal.isEmpty()) {
                                hasText = true;
                                parts.add(new ContentPart.TextPart(refusal));
                            }
                        }
                    }
                }
                case "function_call" -> {
                    hasToolCalls = true;
                    String callId = firstNonEmpty(item.path("call_id").asString(""),
                            item.path("id").asString(""), "call_" + shortId());
                    String name = item.path("name").asString("");
                    JsonNode argsNode = item.get("arguments");
                    JsonNode args = argsNode != null && argsNode.isObject()
                            ? argsNode : parseArgumentsJson(argsNode == null ? "" : argsNode.asString(""));
                    parts.add(new ContentPart.ToolCallPart(callId, name, args));
                }
                default -> {}
            }
        }

        if (!hasText && node.path("output_text").isString() && !node.path("output_text").asString("").isEmpty()) {
            parts.add(new ContentPart.TextPart(node.path("output_text").asString("")));
        }

        String status = node.path("status").asString("");
        String incompleteReason = node.path("incomplete_details").path("reason").asString("");
        StopReason stopReason = mapResponsesStopReason(status, incompleteReason, hasToolCalls);
        return new CanonicalResponse(id, externalModel, parts, stopReason, readCanonicalUsage(node));
    }

    // ---------- IR 编码：CanonicalResponse → OpenAI Responses 非流式响应 ----------

    @Override
    public ObjectNode encodeResponse(CanonicalResponse response) {
        return encodeResponse(response, List.of());
    }

    @Override
    public ObjectNode encodeResponse(CanonicalResponse response, List<CanonicalTool> tools) {
        String id = response.id() != null && !response.id().isEmpty() ? response.id() : "resp_" + shortId();
        String status = toResponsesStatus(response.stopReason());

        ObjectNode root = JsonNodeFactory.instance.objectNode()
                .put("id", id)
                .put("object", "response")
                .put("created_at", Instant.now().getEpochSecond())
                .put("status", status);
        root.putNull("error");
        ObjectNode incompleteDetails = toIncompleteDetails(response.stopReason());
        if (incompleteDetails == null) root.putNull("incomplete_details");
        else root.set("incomplete_details", incompleteDetails);
        root.put("model", response.model());

        StringBuilder reasoning = new StringBuilder();
        StringBuilder text = new StringBuilder();
        List<ContentPart.ToolCallPart> toolCalls = new ArrayList<>();
        for (ContentPart part : response.content()) {
            switch (part) {
                case ContentPart.ReasoningPart r -> reasoning.append(r.text());
                case ContentPart.TextPart t -> text.append(t.text());
                case ContentPart.ToolCallPart tc -> toolCalls.add(tc);
                default -> {}
            }
        }

        ArrayNode outputArr = root.putArray("output");
        if (!reasoning.isEmpty()) {
            ObjectNode rItem = outputArr.addObject()
                    .put("id", "rs_" + shortId())
                    .put("type", "reasoning")
                    .put("status", "completed");
            rItem.putArray("summary").addObject()
                    .put("type", "summary_text")
                    .put("text", reasoning.toString());
        }
        if (!text.isEmpty() || toolCalls.isEmpty()) {
            ObjectNode mItem = outputArr.addObject()
                    .put("id", "msg_" + shortId())
                    .put("type", "message")
                    .put("status", "completed")
                    .put("role", "assistant");
            ArrayNode contentArr = mItem.putArray("content");
            ObjectNode partObj = contentArr.addObject()
                    .put("type", "output_text")
                    .put("text", text.toString());
            partObj.putArray("annotations");
        }
        for (ContentPart.ToolCallPart tc : toolCalls) {
            outputArr.add(toolCallItem(originOf(tools, tc.name()), "fc_" + shortId(),
                    firstNonEmpty(tc.id(), "call_" + shortId()), tc.name(),
                    AbstractOpenAiChatAdapter.stringifyArguments(tc.arguments()), "completed"));
        }

        root.set("usage", encodeResponsesUsage(response.usage()));
        return root;
    }

    private static CanonicalTool.Origin originOf(List<CanonicalTool> tools, String flatName) {
        return tools.stream().filter(t -> t.name().equals(flatName)).map(CanonicalTool::origin)
                .filter(Objects::nonNull).findFirst().orElse(null);
    }

    /** 按工具声明时的原始形态输出调用条目；{@code arguments} 为空表示还没开始。 */
    private static ObjectNode toolCallItem(CanonicalTool.Origin origin, String itemId, String callId, String name,
                                           String arguments, String status) {
        boolean custom = origin != null && origin.custom();
        ObjectNode item = JsonNodeFactory.instance.objectNode()
                .put("id", custom ? "ctc_" + itemId.substring(itemId.indexOf('_') + 1) : itemId)
                .put("type", custom ? "custom_tool_call" : "function_call")
                .put("status", status)
                .put("call_id", callId)
                .put("name", origin == null ? name : origin.name());
        if (origin != null && origin.namespace() != null) item.put("namespace", origin.namespace());
        return custom ? item.put("input", customInput(arguments)) : item.put("arguments", arguments);
    }

    private static String customInput(String arguments) {
        if (arguments.isEmpty()) return "";
        JsonNode args = parseArgumentsJson(arguments);
        return args.path("input").isString() ? args.get("input").asString() : arguments;
    }

    // ---------- IR 流式解码与编码 ----------

    @Override
    public StreamDecoder newStreamDecoder(String externalModel) {
        return new ResponsesStreamDecoder(externalModel);
    }

    @Override
    public StreamEncoder newStreamEncoder(String externalModel) {
        return new ResponsesStreamEncoder(externalModel, List.of());
    }

    @Override
    public StreamEncoder newStreamEncoder(String externalModel, List<CanonicalTool> tools) {
        return new ResponsesStreamEncoder(externalModel, tools);
    }

    private final class ResponsesStreamDecoder implements StreamDecoder {
        private record ToolMeta(int toolIndex, String callId, String name) {}

        private final String externalModel;
        private final Map<String, ToolMeta> toolsByItemId = new HashMap<>();
        private final Map<Integer, ToolMeta> toolsByOutputIndex = new HashMap<>();
        private final Set<Integer> emittedArgsForTool = new HashSet<>();
        private int nextToolIndex;
        private boolean started;
        private boolean finished;
        private boolean sawToolCalls;

        private ResponsesStreamDecoder(String externalModel) {
            this.externalModel = externalModel;
        }

        @Override
        public List<CanonicalStreamEvent> decode(JsonNode event) {
            List<CanonicalStreamEvent> out = new ArrayList<>();
            if (event == null || !event.isObject()) return out;

            String type = event.path("type").asString("");
            switch (type) {
                case "response.created", "response.in_progress" -> ensureStarted(out, event.path("response").path("id").asString(""));
                case "response.output_item.added" -> {
                    ensureStarted(out, "");
                    int outputIdx = event.path("output_index").asInt(0);
                    JsonNode item = event.path("item");
                    if ("function_call".equals(item.path("type").asString(""))) {
                        sawToolCalls = true;
                        String itemId = item.path("id").asString("");
                        String callId = firstNonEmpty(item.path("call_id").asString(""), itemId, "call_" + shortId());
                        String name = item.path("name").asString("");
                        ToolMeta meta = registerTool(outputIdx, itemId, callId, name);
                        out.add(new CanonicalStreamEvent.ToolCallStart(meta.toolIndex(), meta.callId(), meta.name()));
                        String initialArgs = item.path("arguments").asString("");
                        if (!initialArgs.isEmpty()) {
                            emittedArgsForTool.add(meta.toolIndex());
                            out.add(new CanonicalStreamEvent.ToolCallArgsDelta(
                                    meta.toolIndex(), meta.callId(), meta.name(), initialArgs));
                        }
                    }
                }
                case "response.content_part.added", "response.content_part.done", "response.output_text.done",
                        "response.reasoning_summary_part.added", "response.reasoning_summary_part.done",
                        "response.reasoning_summary_text.done", "response.reasoning_text.done" -> ensureStarted(out, "");
                case "response.output_text.delta" -> {
                    ensureStarted(out, "");
                    String delta = event.path("delta").asString("");
                    if (!delta.isEmpty()) {
                        out.add(new CanonicalStreamEvent.TextDelta(delta));
                    }
                }
                case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                    ensureStarted(out, "");
                    String delta = event.path("delta").asString("");
                    if (!delta.isEmpty()) {
                        out.add(new CanonicalStreamEvent.ReasoningDelta(delta));
                    }
                }
                case "response.function_call_arguments.delta" -> {
                    ensureStarted(out, "");
                    String delta = event.path("delta").asString("");
                    ToolMeta meta = resolveOrCreateTool(out, event.path("output_index").asInt(-1),
                            event.path("item_id").asString(""));
                    if (!delta.isEmpty()) {
                        emittedArgsForTool.add(meta.toolIndex());
                        out.add(new CanonicalStreamEvent.ToolCallArgsDelta(
                                meta.toolIndex(), meta.callId(), meta.name(), delta));
                    }
                }
                case "response.function_call_arguments.done" -> {
                    ensureStarted(out, "");
                    ToolMeta meta = resolveTool(event.path("output_index").asInt(-1), event.path("item_id").asString(""));
                    String args = event.path("arguments").asString("");
                    if (meta != null && !emittedArgsForTool.contains(meta.toolIndex()) && !args.isEmpty()) {
                        emittedArgsForTool.add(meta.toolIndex());
                        out.add(new CanonicalStreamEvent.ToolCallArgsDelta(
                                meta.toolIndex(), meta.callId(), meta.name(), args));
                    }
                }
                case "response.output_item.done" -> {
                    ensureStarted(out, "");
                    int outputIdx = event.path("output_index").asInt(-1);
                    JsonNode item = event.path("item");
                    if ("function_call".equals(item.path("type").asString(""))) {
                        sawToolCalls = true;
                        String itemId = item.path("id").asString("");
                        ToolMeta existing = resolveTool(outputIdx, itemId);
                        String args = item.path("arguments").asString("");
                        if (existing == null) {
                            String callId = firstNonEmpty(item.path("call_id").asString(""), itemId, "call_" + shortId());
                            String name = item.path("name").asString("");
                            ToolMeta meta = registerTool(outputIdx, itemId, callId, name);
                            emittedArgsForTool.add(meta.toolIndex());
                            out.add(new CanonicalStreamEvent.ToolCallComplete(
                                    meta.toolIndex(), meta.callId(), meta.name(), parseArgumentsJson(args)));
                        } else if (!emittedArgsForTool.contains(existing.toolIndex()) && !args.isEmpty()) {
                            emittedArgsForTool.add(existing.toolIndex());
                            out.add(new CanonicalStreamEvent.ToolCallArgsDelta(
                                    existing.toolIndex(), existing.callId(), existing.name(), args));
                        }
                    }
                }
                case "response.completed", "response.incomplete" -> {
                    JsonNode resp = event.path("response");
                    ensureStarted(out, resp.path("id").asString(""));
                    if (resp.path("usage").isObject()) {
                        out.add(new CanonicalStreamEvent.UsageDelta(readCanonicalUsage(event)));
                    }
                    if (!finished) {
                        finished = true;
                        String status = resp.path("status").asString(
                                "response.incomplete".equals(type) ? "incomplete" : "completed");
                        String incompleteReason = resp.path("incomplete_details").path("reason").asString("");
                        out.add(new CanonicalStreamEvent.MessageEnd(
                                mapResponsesStopReason(status, incompleteReason, sawToolCalls)));
                    }
                }
                case "response.failed" -> {
                    JsonNode resp = event.path("response");
                    ensureStarted(out, resp.path("id").asString(""));
                    if (resp.path("usage").isObject()) {
                        out.add(new CanonicalStreamEvent.UsageDelta(readCanonicalUsage(event)));
                    }
                    if (!finished) {
                        finished = true;
                        out.add(new CanonicalStreamEvent.MessageEnd(StopReason.OTHER));
                    }
                }
                default -> {}
            }
            return out;
        }

        private void ensureStarted(List<CanonicalStreamEvent> out, String responseId) {
            if (started) return;
            started = true;
            String id = responseId != null && !responseId.isEmpty() ? responseId : "resp_" + shortId();
            out.add(new CanonicalStreamEvent.MessageStart(id, externalModel));
        }

        private ToolMeta registerTool(int outputIdx, String itemId, String callId, String name) {
            ToolMeta meta = new ToolMeta(nextToolIndex++, callId, name);
            if (outputIdx >= 0) toolsByOutputIndex.put(outputIdx, meta);
            if (itemId != null && !itemId.isEmpty()) toolsByItemId.put(itemId, meta);
            return meta;
        }

        private ToolMeta resolveTool(int outputIdx, String itemId) {
            if (itemId != null && !itemId.isEmpty() && toolsByItemId.containsKey(itemId)) {
                return toolsByItemId.get(itemId);
            }
            if (outputIdx >= 0) {
                return toolsByOutputIndex.get(outputIdx);
            }
            return null;
        }

        private ToolMeta resolveOrCreateTool(List<CanonicalStreamEvent> out, int outputIdx, String itemId) {
            ToolMeta existing = resolveTool(outputIdx, itemId);
            if (existing != null) return existing;
            sawToolCalls = true;
            String callId = firstNonEmpty(itemId, "call_" + shortId());
            ToolMeta meta = registerTool(outputIdx, itemId, callId, "");
            out.add(new CanonicalStreamEvent.ToolCallStart(meta.toolIndex(), meta.callId(), meta.name()));
            return meta;
        }
    }

    private static final class ResponsesStreamEncoder implements StreamEncoder {
        private enum OpenKind { NONE, REASONING, MESSAGE, FUNCTION_CALL }

        private final String externalModel;
        private final List<CanonicalTool> tools;
        private CanonicalTool.Origin openOrigin;
        private final long createdAt = Instant.now().getEpochSecond();
        private final List<ObjectNode> completedItems = new ArrayList<>();
        private final StringBuilder openText = new StringBuilder();
        private String responseId = "resp_" + shortId();
        private int sequenceNumber;
        private boolean started;
        private boolean finished;
        private int nextOutputIndex;
        private OpenKind openKind = OpenKind.NONE;
        private int openOutputIndex = -1;
        private String openItemId;
        private int openToolIndex = -1;
        private String openCallId;
        private String openToolName;
        private StopReason stopReason = StopReason.STOP;
        private CanonicalUsage lastUsage = CanonicalUsage.EMPTY;

        private ResponsesStreamEncoder(String externalModel, List<CanonicalTool> tools) {
            this.externalModel = externalModel;
            this.tools = tools;
        }

        @Override
        public List<String> encode(CanonicalStreamEvent event) {
            List<String> frames = new ArrayList<>();
            switch (event) {
                case CanonicalStreamEvent.MessageStart start -> {
                    if (!started && start.id() != null && !start.id().isEmpty()) {
                        this.responseId = start.id();
                    }
                    ensureStarted(frames);
                }
                case CanonicalStreamEvent.ReasoningDelta delta -> {
                    if (delta.text().isEmpty()) break;
                    ensureStarted(frames);
                    if (openKind != OpenKind.REASONING) {
                        closeCurrentItem(frames);
                        openReasoningItem(frames);
                    }
                    openText.append(delta.text());
                    ObjectNode ev = baseEvent("response.reasoning_summary_text.delta")
                            .put("item_id", openItemId)
                            .put("output_index", openOutputIndex)
                            .put("summary_index", 0)
                            .put("delta", delta.text());
                    frames.add(sse("response.reasoning_summary_text.delta", ev));
                }
                case CanonicalStreamEvent.TextDelta delta -> {
                    if (delta.text().isEmpty()) break;
                    ensureStarted(frames);
                    if (openKind != OpenKind.MESSAGE) {
                        closeCurrentItem(frames);
                        openMessageItem(frames);
                    }
                    openText.append(delta.text());
                    ObjectNode ev = baseEvent("response.output_text.delta")
                            .put("item_id", openItemId)
                            .put("output_index", openOutputIndex)
                            .put("content_index", 0)
                            .put("delta", delta.text());
                    frames.add(sse("response.output_text.delta", ev));
                }
                case CanonicalStreamEvent.ToolCallStart tc -> {
                    ensureStarted(frames);
                    closeCurrentItem(frames);
                    openFunctionCallItem(frames, tc.index(), tc.id(), tc.name());
                }
                case CanonicalStreamEvent.ToolCallArgsDelta delta -> {
                    if (delta.argumentsDelta().isEmpty()) break;
                    ensureStarted(frames);
                    if (openKind != OpenKind.FUNCTION_CALL || openToolIndex != delta.index()) {
                        closeCurrentItem(frames);
                        openFunctionCallItem(frames, delta.index(), delta.id(), delta.name());
                    }
                    openText.append(delta.argumentsDelta());
                    if (openOrigin != null && openOrigin.custom()) break; // 参数是 JSON 包装，收齐后才能取出原文
                    ObjectNode ev = baseEvent("response.function_call_arguments.delta")
                            .put("item_id", openItemId)
                            .put("output_index", openOutputIndex)
                            .put("delta", delta.argumentsDelta());
                    frames.add(sse("response.function_call_arguments.delta", ev));
                }
                case CanonicalStreamEvent.ToolCallComplete tc -> {
                    ensureStarted(frames);
                    closeCurrentItem(frames);
                    openFunctionCallItem(frames, tc.index(), tc.id(), tc.name());
                    String argsJson = AbstractOpenAiChatAdapter.stringifyArguments(tc.arguments());
                    openText.append(argsJson);
                    if (openOrigin == null || !openOrigin.custom()) {
                        ObjectNode ev = baseEvent("response.function_call_arguments.delta")
                                .put("item_id", openItemId)
                                .put("output_index", openOutputIndex)
                                .put("delta", argsJson);
                        frames.add(sse("response.function_call_arguments.delta", ev));
                    }
                    closeCurrentItem(frames);
                }
                case CanonicalStreamEvent.UsageDelta usage -> this.lastUsage = usage.usage();
                case CanonicalStreamEvent.MessageEnd end -> this.stopReason = end.stopReason();
            }
            return frames;
        }

        @Override
        public List<String> finish() {
            if (finished) return List.of();
            List<String> frames = new ArrayList<>();
            ensureStarted(frames);
            closeCurrentItem(frames);

            String status = toResponsesStatus(stopReason);
            String eventType = "incomplete".equals(status) ? "response.incomplete" : "response.completed";
            ObjectNode finalResponse = responseSnapshot(status, completedItems, lastUsage, toIncompleteDetails(stopReason));
            ObjectNode ev = baseEvent(eventType);
            ev.set("response", finalResponse);
            frames.add(sse(eventType, ev));
            finished = true;
            return frames;
        }

        private void ensureStarted(List<String> frames) {
            if (started) return;
            started = true;
            ObjectNode created = baseEvent("response.created");
            created.set("response", responseSnapshot("in_progress", List.of(), null, null));
            frames.add(sse("response.created", created));

            ObjectNode inProgress = baseEvent("response.in_progress");
            inProgress.set("response", responseSnapshot("in_progress", List.of(), null, null));
            frames.add(sse("response.in_progress", inProgress));
        }

        private void openReasoningItem(List<String> frames) {
            openKind = OpenKind.REASONING;
            openOutputIndex = nextOutputIndex++;
            openItemId = "rs_" + shortId();
            openText.setLength(0);

            ObjectNode item = JsonNodeFactory.instance.objectNode()
                    .put("id", openItemId)
                    .put("type", "reasoning")
                    .put("status", "in_progress");
            item.putArray("summary");
            ObjectNode added = baseEvent("response.output_item.added").put("output_index", openOutputIndex);
            added.set("item", item);
            frames.add(sse("response.output_item.added", added));

            ObjectNode partAdded = baseEvent("response.reasoning_summary_part.added")
                    .put("item_id", openItemId)
                    .put("output_index", openOutputIndex)
                    .put("summary_index", 0);
            partAdded.putObject("part").put("type", "summary_text").put("text", "");
            frames.add(sse("response.reasoning_summary_part.added", partAdded));
        }

        private void openMessageItem(List<String> frames) {
            openKind = OpenKind.MESSAGE;
            openOutputIndex = nextOutputIndex++;
            openItemId = "msg_" + shortId();
            openText.setLength(0);

            ObjectNode item = JsonNodeFactory.instance.objectNode()
                    .put("id", openItemId)
                    .put("type", "message")
                    .put("status", "in_progress")
                    .put("role", "assistant");
            item.putArray("content");
            ObjectNode added = baseEvent("response.output_item.added").put("output_index", openOutputIndex);
            added.set("item", item);
            frames.add(sse("response.output_item.added", added));

            ObjectNode partAdded = baseEvent("response.content_part.added")
                    .put("item_id", openItemId)
                    .put("output_index", openOutputIndex)
                    .put("content_index", 0);
            ObjectNode part = partAdded.putObject("part").put("type", "output_text").put("text", "");
            part.putArray("annotations");
            frames.add(sse("response.content_part.added", partAdded));
        }

        private void openFunctionCallItem(List<String> frames, int toolIndex, String callId, String name) {
            openKind = OpenKind.FUNCTION_CALL;
            openOutputIndex = nextOutputIndex++;
            openItemId = "fc_" + shortId();
            openToolIndex = toolIndex;
            openCallId = firstNonEmpty(callId, "call_" + shortId());
            openToolName = name != null ? name : "";
            openOrigin = originOf(tools, openToolName);
            openText.setLength(0);

            ObjectNode item = toolCallItem(openOrigin, openItemId, openCallId, openToolName, "", "in_progress");
            openItemId = item.get("id").asString();
            ObjectNode added = baseEvent("response.output_item.added").put("output_index", openOutputIndex);
            added.set("item", item);
            frames.add(sse("response.output_item.added", added));
        }

        private void closeCurrentItem(List<String> frames) {
            if (openKind == OpenKind.NONE) return;
            String fullText = openText.toString();
            switch (openKind) {
                case REASONING -> {
                    ObjectNode textDone = baseEvent("response.reasoning_summary_text.done")
                            .put("item_id", openItemId)
                            .put("output_index", openOutputIndex)
                            .put("summary_index", 0)
                            .put("text", fullText);
                    frames.add(sse("response.reasoning_summary_text.done", textDone));

                    ObjectNode partDone = baseEvent("response.reasoning_summary_part.done")
                            .put("item_id", openItemId)
                            .put("output_index", openOutputIndex)
                            .put("summary_index", 0);
                    partDone.putObject("part").put("type", "summary_text").put("text", fullText);
                    frames.add(sse("response.reasoning_summary_part.done", partDone));

                    ObjectNode item = JsonNodeFactory.instance.objectNode()
                            .put("id", openItemId)
                            .put("type", "reasoning")
                            .put("status", "completed");
                    item.putArray("summary").addObject().put("type", "summary_text").put("text", fullText);
                    completedItems.add(item);

                    ObjectNode itemDone = baseEvent("response.output_item.done").put("output_index", openOutputIndex);
                    itemDone.set("item", item);
                    frames.add(sse("response.output_item.done", itemDone));
                }
                case MESSAGE -> {
                    ObjectNode textDone = baseEvent("response.output_text.done")
                            .put("item_id", openItemId)
                            .put("output_index", openOutputIndex)
                            .put("content_index", 0)
                            .put("text", fullText);
                    frames.add(sse("response.output_text.done", textDone));

                    ObjectNode partDone = baseEvent("response.content_part.done")
                            .put("item_id", openItemId)
                            .put("output_index", openOutputIndex)
                            .put("content_index", 0);
                    partDone.putObject("part").put("type", "output_text").put("text", fullText).putArray("annotations");
                    frames.add(sse("response.content_part.done", partDone));

                    ObjectNode item = JsonNodeFactory.instance.objectNode()
                            .put("id", openItemId)
                            .put("type", "message")
                            .put("status", "completed")
                            .put("role", "assistant");
                    item.putArray("content").addObject()
                            .put("type", "output_text")
                            .put("text", fullText)
                            .putArray("annotations");
                    completedItems.add(item);

                    ObjectNode itemDone = baseEvent("response.output_item.done").put("output_index", openOutputIndex);
                    itemDone.set("item", item);
                    frames.add(sse("response.output_item.done", itemDone));
                }
                case FUNCTION_CALL -> {
                    String args = fullText.isEmpty() ? "{}" : fullText;
                    ObjectNode item = toolCallItem(openOrigin, openItemId, openCallId, openToolName, args, "completed");
                    if (openOrigin != null && openOrigin.custom()) {
                        String input = item.get("input").asString();
                        frames.add(sse("response.custom_tool_call_input.delta",
                                baseEvent("response.custom_tool_call_input.delta").put("item_id", openItemId)
                                        .put("output_index", openOutputIndex).put("delta", input)));
                        frames.add(sse("response.custom_tool_call_input.done",
                                baseEvent("response.custom_tool_call_input.done").put("item_id", openItemId)
                                        .put("output_index", openOutputIndex).put("input", input)));
                    } else {
                        frames.add(sse("response.function_call_arguments.done",
                                baseEvent("response.function_call_arguments.done").put("item_id", openItemId)
                                        .put("output_index", openOutputIndex).put("arguments", args)));
                    }
                    completedItems.add(item);

                    ObjectNode itemDone = baseEvent("response.output_item.done").put("output_index", openOutputIndex);
                    itemDone.set("item", item);
                    frames.add(sse("response.output_item.done", itemDone));
                }
            }
            openKind = OpenKind.NONE;
            openOutputIndex = -1;
            openItemId = null;
            openToolIndex = -1;
            openCallId = null;
            openToolName = null;
            openText.setLength(0);
        }

        private ObjectNode responseSnapshot(String status, List<ObjectNode> outputItems,
                                            CanonicalUsage usage, ObjectNode incompleteDetails) {
            ObjectNode resp = JsonNodeFactory.instance.objectNode()
                    .put("id", responseId)
                    .put("object", "response")
                    .put("created_at", createdAt)
                    .put("status", status);
            resp.putNull("error");
            if (incompleteDetails == null) resp.putNull("incomplete_details");
            else resp.set("incomplete_details", incompleteDetails);
            resp.put("model", externalModel);
            ArrayNode outArr = resp.putArray("output");
            outputItems.forEach(outArr::add);
            if (usage == null) resp.putNull("usage");
            else resp.set("usage", encodeResponsesUsage(usage));
            return resp;
        }

        private ObjectNode baseEvent(String type) {
            return JsonNodeFactory.instance.objectNode()
                    .put("type", type)
                    .put("sequence_number", sequenceNumber++);
        }

        private static String sse(String event, ObjectNode data) {
            return "event: " + event + "\ndata: " + data + "\n\n";
        }
    }

    // ---------- 辅助方法 ----------

    private static void decodeInputItem(JsonNode item, List<CanonicalMessage> systemMessages,
                                        List<CanonicalMessage> messages) {
        if (item == null || item.isNull()) return;
        if (item.isString()) {
            messages.add(new CanonicalMessage(CanonicalMessage.Role.USER,
                    List.of(new ContentPart.TextPart(item.asString("")))));
            return;
        }
        if (!item.isObject()) return;

        String type = item.path("type").asString("");
        switch (type) {
            case "function_call" -> {
                String callId = firstNonEmpty(item.path("call_id").asString(""),
                        item.path("id").asString(""), "call_" + shortId());
                String name = flatName(item.path("namespace").asString(null), item.path("name").asString(""));
                JsonNode argsNode = item.get("arguments");
                JsonNode args = argsNode != null && argsNode.isObject()
                        ? argsNode : parseArgumentsJson(argsNode == null ? "" : argsNode.asString(""));
                appendAssistantParts(messages, List.of(new ContentPart.ToolCallPart(callId, name, args)));
            }
            case "custom_tool_call" -> appendAssistantParts(messages, List.of(new ContentPart.ToolCallPart(
                    item.path("call_id").asString(""),
                    flatName(item.path("namespace").asString(null), item.path("name").asString("")),
                    JsonNodeFactory.instance.objectNode().put("input", item.path("input").asString("")))));
            case "function_call_output", "custom_tool_call_output" -> {
                JsonNode output = item.get("output");
                List<ContentPart> content = output != null && output.isObject()
                        ? List.of(new ContentPart.TextPart(output.toString())) : decodeMessageContent(output);
                messages.add(new CanonicalMessage(CanonicalMessage.Role.TOOL, List.of(
                        new ContentPart.ToolResultPart(item.path("call_id").asString(""), null, content, false))));
            }
            case "reasoning" -> {
                String reasoningText = extractReasoningItemText(item);
                if (!reasoningText.isEmpty()) {
                    appendAssistantParts(messages, List.of(new ContentPart.ReasoningPart(reasoningText)));
                }
            }
            case "", "message" -> {
                String role = item.path("role").asString("user");
                switch (role) {
                    case "system", "developer" -> {
                        String text = extractTextContent(item.get("content"));
                        if (!text.isEmpty()) {
                            // 对话开始后的 developer 消息留在原位，提前会打乱上下文和缓存前缀
                            (messages.isEmpty() ? systemMessages : messages).add(new CanonicalMessage(CanonicalMessage.Role.SYSTEM,
                                    List.of(new ContentPart.TextPart(text))));
                        }
                    }
                    case "assistant" -> {
                        List<ContentPart> parts = decodeMessageContent(item.get("content"));
                        if (!parts.isEmpty()) appendAssistantParts(messages, parts);
                    }
                    default -> {
                        List<ContentPart> parts = decodeMessageContent(item.get("content"));
                        messages.add(new CanonicalMessage(CanonicalMessage.Role.USER, parts));
                    }
                }
            }
            default -> {
                // 其他未知 item 若含文本内容则尽量降级为 user 文本，否则忽略
                String text = extractTextContent(item.get("content"));
                if (!text.isEmpty()) {
                    messages.add(new CanonicalMessage(CanonicalMessage.Role.USER,
                            List.of(new ContentPart.TextPart(text))));
                }
            }
        }
    }

    /** 将紧邻的 assistant 消息项（如 reasoning + message + 并行 function_call）合并为一条 IR ASSISTANT 消息。 */
    private static void appendAssistantParts(List<CanonicalMessage> messages, List<ContentPart> newParts) {
        if (newParts.isEmpty()) return;
        if (!messages.isEmpty() && messages.getLast().role() == CanonicalMessage.Role.ASSISTANT) {
            List<ContentPart> merged = new ArrayList<>(messages.getLast().parts());
            merged.addAll(newParts);
            messages.set(messages.size() - 1, new CanonicalMessage(CanonicalMessage.Role.ASSISTANT, merged));
        } else {
            messages.add(new CanonicalMessage(CanonicalMessage.Role.ASSISTANT, newParts));
        }
    }

    private static List<ContentPart> decodeMessageContent(JsonNode content) {
        List<ContentPart> parts = new ArrayList<>();
        if (content == null || content.isNull()) return parts;
        if (content.isString()) {
            parts.add(new ContentPart.TextPart(content.asString("")));
            return parts;
        }
        if (content.isArray()) {
            for (JsonNode part : content) {
                if (part.isString()) {
                    parts.add(new ContentPart.TextPart(part.asString("")));
                    continue;
                }
                if (!part.isObject()) continue;
                String type = part.path("type").asString("");
                switch (type) {
                    case "input_text", "output_text", "text" -> {
                        String text = part.path("text").asString("");
                        if (!text.isEmpty()) parts.add(new ContentPart.TextPart(text));
                    }
                    case "refusal" -> {
                        String refusal = part.path("refusal").asString("");
                        if (!refusal.isEmpty()) parts.add(new ContentPart.TextPart(refusal));
                    }
                    case "input_image", "image_url" -> {
                        JsonNode imgNode = part.get("image_url");
                        String url = imgNode == null ? "" : imgNode.isString()
                                ? imgNode.asString("") : imgNode.path("url").asString("");
                        if (!url.isEmpty()) parts.add(MediaParts.image(url));
                    }
                    case "input_file" -> parts.add(MediaParts.file(part.path("file_data").asString(""),
                            part.path("file_url").asString(""), part.path("filename").asString(null)));
                    case "input_audio" -> throw MediaParts.unsupported("audio input");
                    default -> {}
                }
            }
        }
        return parts;
    }

    private static void encodeUserInputItems(ArrayNode inputArr, CanonicalMessage msg) {
        List<ContentPart> regular = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            if (part instanceof ContentPart.ToolResultPart tr) {
                encodeFunctionCallOutput(inputArr, tr);
            } else {
                regular.add(part);
            }
        }
        if (regular.isEmpty()) return;
        if (regular.size() == 1 && regular.getFirst() instanceof ContentPart.TextPart(String text)) {
            inputArr.addObject().put("type", "message").put("role", "user").put("content", text);
            return;
        }
        encodeInputContent(inputArr.addObject().put("type", "message").put("role", "user").putArray("content"), regular);
    }

    private static void encodeInputContent(ArrayNode contentArr, List<ContentPart> parts) {
        for (ContentPart part : parts) {
            switch (part) {
                case ContentPart.TextPart t -> contentArr.addObject()
                        .put("type", "input_text")
                        .put("text", t.text());
                case ContentPart.ImagePart img -> {
                    String url = img.resolveUrl();
                    if (url != null && !url.isEmpty()) {
                        contentArr.addObject()
                                .put("type", "input_image")
                                .put("image_url", url)
                                .put("detail", "auto");
                    }
                }
                case ContentPart.FilePart file -> {
                    ObjectNode node = contentArr.addObject().put("type", "input_file");
                    if (file.url() != null) node.put("file_url", file.url());
                    else node.put("filename", file.filename() != null ? file.filename() : "file.pdf").put("file_data", file.dataUri());
                }
                default -> {}
            }
        }
    }

    private static void encodeAssistantInputItems(ArrayNode inputArr, CanonicalMessage msg) {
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
            inputArr.addObject()
                    .put("type", "message")
                    .put("role", "assistant")
                    .put("content", text.toString());
        }
        for (ContentPart.ToolCallPart tc : toolCalls) {
            inputArr.addObject()
                    .put("type", "function_call")
                    .put("call_id", ToolCallIds.forUpstream(tc.id()))
                    .put("name", tc.name())
                    .put("arguments", AbstractOpenAiChatAdapter.stringifyArguments(tc.arguments()));
        }
    }

    private static void encodeFunctionCallOutput(ArrayNode inputArr, ContentPart.ToolResultPart tr) {
        ObjectNode item = inputArr.addObject()
                .put("type", "function_call_output")
                .put("call_id", ToolCallIds.forUpstream(tr.toolCallId()));
        if (tr.media().isEmpty()) item.put("output", tr.text());
        else encodeInputContent(item.putArray("output"), tr.content());
    }

    private static String extractReasoningItemText(JsonNode item) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode s : item.path("summary")) {
            String t = s.isString() ? s.asString("") : s.path("text").asString("");
            if (!t.isEmpty()) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(t);
            }
        }
        if (!sb.isEmpty()) return sb.toString();
        for (JsonNode c : item.path("content")) {
            String t = c.isString() ? c.asString("") : c.path("text").asString("");
            if (!t.isEmpty()) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(t);
            }
        }
        return sb.toString();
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
        if (node.isObject() && Set.of("function", "custom").contains(node.path("type").asString(""))) {
            String name = firstNonEmpty(node.path("name").asString(""), node.path("function").path("name").asString(""));
            if (!name.isEmpty()) return CanonicalToolChoice.specific(flatName(node.path("namespace").asString(null), name));
        }
        return null;
    }

    static StopReason mapResponsesStopReason(String status, String incompleteReason, boolean hasToolCalls) {
        if ("incomplete".equals(status)) {
            if ("content_filter".equals(incompleteReason)) return StopReason.CONTENT_FILTER;
            return StopReason.LENGTH;
        }
        if ("failed".equals(status) || "cancelled".equals(status)) {
            return StopReason.OTHER;
        }
        return hasToolCalls ? StopReason.TOOL_CALLS : StopReason.STOP;
    }

    private static String toResponsesStatus(StopReason reason) {
        if (reason == StopReason.LENGTH || reason == StopReason.CONTENT_FILTER) return "incomplete";
        return "completed";
    }

    private static ObjectNode toIncompleteDetails(StopReason reason) {
        if (reason == StopReason.LENGTH) {
            return JsonNodeFactory.instance.objectNode().put("reason", "max_output_tokens");
        }
        if (reason == StopReason.CONTENT_FILTER) {
            return JsonNodeFactory.instance.objectNode().put("reason", "content_filter");
        }
        return null;
    }

    static ObjectNode encodeResponsesUsage(CanonicalUsage usage) {
        CanonicalUsage u = usage == null ? CanonicalUsage.EMPTY : usage;
        ObjectNode node = JsonNodeFactory.instance.objectNode()
                .put("input_tokens", u.totalPromptTokens());
        ObjectNode inDetails = node.putObject("input_tokens_details")
                .put("cached_tokens", u.cacheReadTokens());
        if (u.cacheWriteTokens() > 0) {
            inDetails.put("cache_write_tokens", u.cacheWriteTokens());
        }
        node.put("output_tokens", u.outputTokens());
        node.putObject("output_tokens_details")
                .put("reasoning_tokens", u.reasoningTokens());
        node.put("total_tokens", u.totalTokens());
        return node;
    }

    private static JsonNode parseArgumentsJson(String raw) {
        if (raw == null || raw.isBlank()) return JsonNodeFactory.instance.objectNode();
        try {
            JsonNode parsed = JSON.readTree(raw);
            return parsed.isObject() ? parsed : JsonNodeFactory.instance.objectNode().set("value", parsed);
        } catch (JacksonException e) {
            return JsonNodeFactory.instance.objectNode().put("_raw", raw);
        }
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
