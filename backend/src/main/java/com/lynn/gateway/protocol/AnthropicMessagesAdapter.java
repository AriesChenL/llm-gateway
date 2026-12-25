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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Anthropic Messages 原生协议适配器（支持入口/上游全双工 IR 适配与同协议直通）。 */
@Component
public class AnthropicMessagesAdapter implements ProtocolAdapter {
    private static final String DEFAULT_VERSION = "2023-06-01";
    private static final int DEFAULT_MAX_TOKENS = 4096;
    /** 由网关补在非 Anthropic 模型思考块上的签名。 */
    private static final String FOREIGN_SIGNATURE = "llmgw-foreign-thinking";
    private static final Pattern MODEL_VERSION =
            Pattern.compile("(?:opus|sonnet|haiku|fable|mythos)-(\\d{1,2})(?:-(\\d{1,2}))?(?!\\d)");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Override
    public Protocol protocol() {
        return Protocol.ANTHROPIC;
    }

    @Override
    public boolean supportsIngress() {
        return true;
    }

    @Override
    public Map<String, String> sanitizedIngressHeaders(boolean stream) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Accept", stream ? "text/event-stream" : "application/json");
        headers.put("x-api-key", "sk-ant-****playground");
        headers.put("anthropic-version", DEFAULT_VERSION);
        return headers;
    }

    @Override
    public ObjectNode buildPlaygroundRequest(CanonicalRequest request, boolean enablePromptCaching) {
        ObjectNode body = JsonNodeFactory.instance.objectNode()
                .put("model", request.model())
                .put("max_tokens", request.maxTokens() != null ? request.maxTokens() : DEFAULT_MAX_TOKENS)
                .put("stream", request.stream());

        String sys = request.joinedSystemText();
        if (!sys.isEmpty()) {
            if (enablePromptCaching) {
                ObjectNode sysBlock = body.putArray("system").addObject()
                        .put("type", "text")
                        .put("text", sys);
                sysBlock.putObject("cache_control").put("type", "ephemeral");
            } else {
                body.put("system", sys);
            }
        }

        // Anthropic 要求交替角色；若出现连续同角色自动合并为 content block 数组，并在开启缓存时给末尾消息打断点
        record GroupedMsg(String role, List<String> texts) {}
        List<GroupedMsg> grouped = new ArrayList<>();
        for (CanonicalMessage m : request.messages()) {
            if (m.role() == CanonicalMessage.Role.SYSTEM) continue;
            String role = m.role() == CanonicalMessage.Role.ASSISTANT ? "assistant" : "user";
            String text = m.joinedText();
            if (!grouped.isEmpty() && grouped.getLast().role().equals(role)) {
                grouped.getLast().texts().add(text);
            } else {
                List<String> list = new ArrayList<>();
                list.add(text);
                grouped.add(new GroupedMsg(role, list));
            }
        }

        ArrayNode messagesArr = body.putArray("messages");
        for (int i = 0; i < grouped.size(); i++) {
            GroupedMsg g = grouped.get(i);
            boolean isLast = i == grouped.size() - 1;
            ObjectNode mNode = messagesArr.addObject().put("role", g.role());
            if ((enablePromptCaching && isLast) || g.texts().size() > 1) {
                ArrayNode blocks = mNode.putArray("content");
                for (int j = 0; j < g.texts().size(); j++) {
                    ObjectNode block = blocks.addObject()
                            .put("type", "text")
                            .put("text", g.texts().get(j));
                    if (enablePromptCaching && isLast && j == g.texts().size() - 1) {
                        block.putObject("cache_control").put("type", "ephemeral");
                    }
                }
            } else {
                mNode.put("content", g.texts().getFirst());
            }
        }

        if (request.temperature() != null) body.put("temperature", request.temperature());
        return body;
    }

    @Override
    public String extractNativeFinishReason(JsonNode responseNode) {
        if (responseNode == null || !responseNode.isObject()) return null;
        String sr = responseNode.path("stop_reason").asString("");
        return sr.isEmpty() ? null : sr;
    }

    @Override
    public String extractNativeStreamFinishReason(JsonNode eventNode) {
        if (eventNode == null || !eventNode.isObject()) return null;
        String sr = eventNode.path("delta").path("stop_reason").asString("");
        return sr.isEmpty() ? null : sr;
    }

    @Override
    public String formatStopReason(StopReason stopReason) {
        return toAnthropicStopReason(stopReason);
    }

    @Override
    public String path() {
        return "/v1/messages";
    }

    @Override
    public String clientKey(HttpServletRequest request) {
        if (request == null) return null;
        String key = request.getHeader("x-api-key");
        return key != null ? key : ProtocolAdapter.bearerToken(request);
    }

    @Override
    public ObjectNode probeBody(String upstreamModel) {
        ObjectNode body = JsonNodeFactory.instance.objectNode().put("model", upstreamModel).put("max_tokens", 1);
        body.putArray("messages").addObject().put("role", "user").put("content", "ping");
        return body;
    }

    @Override
    public void applyUpstreamHeaders(HttpRequest.Builder upstream, String upstreamKey, HttpServletRequest client) {
        upstream.header("x-api-key", upstreamKey);
        String version = client == null ? null : client.getHeader("anthropic-version");
        upstream.header("anthropic-version", version != null ? version : DEFAULT_VERSION);
        String beta = client == null ? null : client.getHeader("anthropic-beta");
        if (beta != null) upstream.header("anthropic-beta", beta);
    }

    @Override
    public String conversationPrefix(ObjectNode body) {
        return body.path("system").toString() + body.path("messages").path(0).toString();
    }

    /**
     * input_tokens 不含缓存 token。流式响应在 message_start 里给一次用量，在 message_delta 里再给累计值，
     * 所以出现的字段直接覆盖之前的值。
     */
    @Override
    public void readUsage(JsonNode node, Usage usage) {
        JsonNode u = node.has("message") ? node.path("message").path("usage") : node.path("usage");
        if (!u.isObject()) return;
        if (u.path("input_tokens").isNumber()) usage.input = u.get("input_tokens").asLong();
        if (u.path("output_tokens").isNumber()) usage.output = u.get("output_tokens").asLong();
        if (u.path("cache_read_input_tokens").isNumber()) usage.cacheRead = u.get("cache_read_input_tokens").asLong();
        if (u.path("cache_creation_input_tokens").isNumber()) usage.cacheWrite = u.get("cache_creation_input_tokens").asLong();
        JsonNode longCache = u.path("cache_creation").path("ephemeral_1h_input_tokens");
        if (longCache.isNumber()) usage.cacheWrite1h = longCache.asLong();
    }

    @Override
    public String errorBody(String type, String message) {
        ObjectNode root = JsonNodeFactory.instance.objectNode().put("type", "error");
        root.putObject("error").put("type", type).put("message", message);
        return root.toString();
    }

    @Override
    public String upstreamErrorBody(int status, String message) {
        // Claude Code 靠这句话识别上下文超长并自动压缩
        return errorBody(ProtocolAdapter.errorType(status), ProtocolAdapter.isContextOverflow(message)
                && !message.contains("prompt is too long") ? "prompt is too long: " + message : message);
    }

    @Override
    public String streamErrorFrame(String type, String message) {
        return "event: error\n" + ProtocolAdapter.super.streamErrorFrame(type, message);
    }

    @Override
    public String extractErrorMessage(byte[] body) {
        if (body == null || body.length == 0) return "upstream returned an error";
        String raw = new String(body, StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) return "upstream returned an error";
        try {
            JsonNode root = JSON.readTree(raw);
            String msg = root.path("error").path("message").asString("");
            if (!msg.isEmpty()) return msg;
        } catch (JacksonException ignored) {
            // 非 JSON 原样返回
        }
        return raw;
    }

    // ---------- IR 解码：Anthropic Messages 请求 → CanonicalRequest ----------

    @Override
    public CanonicalRequest decodeRequest(ObjectNode body, String upstreamModel, boolean stream) {
        List<CanonicalMessage> systemMessages = new ArrayList<>();
        JsonNode sysNode = body.get("system");
        if (sysNode != null && sysNode.isString() && !sysNode.asString().isEmpty()) {
            systemMessages.add(new CanonicalMessage(CanonicalMessage.Role.SYSTEM,
                    List.of(new ContentPart.TextPart(sysNode.asString()))));
        } else if (sysNode != null && sysNode.isArray()) {
            List<ContentPart> sysParts = new ArrayList<>();
            for (JsonNode b : sysNode) {
                String t = b.path("text").asString("");
                if (!t.isEmpty()) sysParts.add(new ContentPart.TextPart(t));
            }
            if (!sysParts.isEmpty()) {
                systemMessages.add(new CanonicalMessage(CanonicalMessage.Role.SYSTEM, sysParts));
            }
        }

        List<CanonicalMessage> messages = new ArrayList<>();
        for (JsonNode m : body.path("messages")) {
            if (!m.isObject()) continue;
            String roleStr = m.path("role").asString("user");
            CanonicalMessage.Role role = switch (roleStr) {
                case "assistant" -> CanonicalMessage.Role.ASSISTANT;
                case "system" -> CanonicalMessage.Role.SYSTEM; // Claude Code 会在对话中途插入系统提醒
                default -> CanonicalMessage.Role.USER;
            };
            List<ContentPart> parts = decodeContentBlocks(m.get("content"));
            messages.add(new CanonicalMessage(role, parts));
        }

        List<CanonicalTool> tools = new ArrayList<>();
        String serverTool = null;
        for (JsonNode t : body.path("tools")) {
            if (!t.isObject()) continue;
            String type = t.path("type").asString("custom");
            if (!"custom".equals(type)) {
                serverTool = type;
                continue;
            }
            String name = t.path("name").asString("");
            if (!name.isEmpty()) {
                tools.add(new CanonicalTool(name, t.path("description").asString(""), t.get("input_schema")));
            }
        }
        // web_search 等由 Anthropic 服务端执行，其他上游没有；只剩它时继续发出去只会得到编造的结果
        if (tools.isEmpty() && serverTool != null) throw MediaParts.unsupported("server tool " + serverTool);

        CanonicalToolChoice toolChoice = decodeToolChoice(body.get("tool_choice"));
        Double temperature = body.path("temperature").isNumber() ? body.get("temperature").asDouble() : null;
        Double topP = body.path("top_p").isNumber() ? body.get("top_p").asDouble() : null;
        Integer maxTokens = body.path("max_tokens").isNumber() ? body.get("max_tokens").asInt() : null;

        List<String> stopSequences = new ArrayList<>();
        for (JsonNode s : body.path("stop_sequences")) {
            if (s.isString()) stopSequences.add(s.asString());
        }

        return new CanonicalRequest(upstreamModel, stream, systemMessages, messages, tools, toolChoice,
                temperature, topP, maxTokens, stopSequences, Map.of(), decodeOptions(body));
    }

    private static CanonicalRequest.Options decodeOptions(ObjectNode body) {
        JsonNode output = body.path("output_config");
        JsonNode format = output.path("format").isObject() ? output.path("format") : body.path("output_format");
        CanonicalRequest.ResponseFormat responseFormat = "json_schema".equals(format.path("type").asString(""))
                ? new CanonicalRequest.ResponseFormat("response", format.get("schema"), true) : null;
        String effort = output.path("effort").asString("");
        JsonNode thinking = body.path("thinking");
        if ("disabled".equals(thinking.path("type").asString(""))) {
            effort = "none";
        } else if (effort.isEmpty() && thinking.path("budget_tokens").isNumber()) {
            long budget = thinking.get("budget_tokens").asLong();
            effort = budget <= 4096 ? "low" : budget <= 16384 ? "medium" : "high";
        }
        JsonNode noParallel = body.path("tool_choice").path("disable_parallel_tool_use");
        return new CanonicalRequest.Options(responseFormat, effort.isEmpty() ? null : effort,
                noParallel.isBoolean() ? !noParallel.asBoolean() : null);
    }

    /** 历史里由网关补签的思考块来自别的模型，官方上游校验签名会 400，直通前去掉。 */
    @Override
    public ObjectNode preparePassthroughBody(ObjectNode originalBody, String upstreamModel, boolean stream) {
        ObjectNode copy = ProtocolAdapter.super.preparePassthroughBody(originalBody, upstreamModel, stream);
        ArrayNode messages = JsonNodeFactory.instance.arrayNode();
        boolean changed = false;
        for (JsonNode message : copy.path("messages")) {
            ArrayNode kept = JsonNodeFactory.instance.arrayNode();
            for (JsonNode block : message.path("content")) {
                if (!block.path("signature").asString("").startsWith(FOREIGN_SIGNATURE)) kept.add(block);
            }
            if (!message.path("content").isArray() || kept.size() == message.path("content").size()) {
                messages.add(message);
                continue;
            }
            changed = true;
            if (kept.isEmpty()) continue;
            ObjectNode cleaned = ((ObjectNode) message).deepCopy();
            cleaned.set("content", kept);
            messages.add(cleaned);
        }
        if (changed) copy.set("messages", messages);
        return copy;
    }

    // ---------- IR 编码：CanonicalRequest → Anthropic Messages 请求 ----------

    @Override
    public ObjectNode encodeRequest(CanonicalRequest request) {
        ObjectNode body = JsonNodeFactory.instance.objectNode()
                .put("model", request.model())
                .put("max_tokens", request.maxTokens() != null ? request.maxTokens() : defaultMaxTokens(request.model()));
        if (request.stream()) body.put("stream", true);

        String sys = request.joinedSystemText();
        CanonicalRequest.ResponseFormat format = request.options().responseFormat();
        if (format != null && format.schema() == null) {
            sys = (sys.isEmpty() ? "" : sys + "\n\n") + AbstractOpenAiChatAdapter.jsonInstruction(format);
        }
        if (!sys.isEmpty()) body.putArray("system").addObject().put("type", "text").put("text", sys);

        ArrayNode messagesArr = body.putArray("messages");
        String lastRole = null;
        ArrayNode lastBlocks = null;

        for (CanonicalMessage msg : request.messages()) {
            // 中途的系统提醒并入 user 消息，不能丢
            String anthropicRole = msg.role() == CanonicalMessage.Role.ASSISTANT ? "assistant" : "user";
            List<ObjectNode> blocks = encodeAnthropicBlocks(msg.parts());
            if (blocks.isEmpty()) continue;

            if (anthropicRole.equals(lastRole)) {
                blocks.forEach(lastBlocks::add);
            } else {
                ObjectNode mObj = messagesArr.addObject().put("role", anthropicRole);
                ArrayNode blocksArr = mObj.putArray("content");
                blocks.forEach(blocksArr::add);
                lastRole = anthropicRole;
                lastBlocks = blocksArr;
            }
        }

        // OpenAI 的取值范围是 0-2，Anthropic 是 0-1
        if (request.temperature() != null) body.put("temperature", Math.min(1.0, request.temperature()));
        if (request.topP() != null) body.put("top_p", request.topP());
        if (!request.stopSequences().isEmpty()) {
            ArrayNode stops = body.putArray("stop_sequences");
            request.stopSequences().forEach(stops::add);
        }

        if (!request.tools().isEmpty()) {
            ArrayNode toolsArr = body.putArray("tools");
            for (CanonicalTool t : request.tools()) {
                ObjectNode toolObj = toolsArr.addObject().put("name", t.name());
                if (t.description() != null && !t.description().isEmpty()) toolObj.put("description", t.description());
                if (t.parametersSchema() != null && !t.parametersSchema().isNull()) {
                    toolObj.set("input_schema", t.parametersSchema());
                } else {
                    toolObj.putObject("input_schema").put("type", "object").putObject("properties");
                }
            }
        }

        if (request.toolChoice() != null) {
            switch (request.toolChoice().mode()) {
                case AUTO -> body.putObject("tool_choice").put("type", "auto");
                case REQUIRED -> body.putObject("tool_choice").put("type", "any");
                case NONE -> body.putObject("tool_choice").put("type", "none");
                case SPECIFIC -> body.putObject("tool_choice")
                        .put("type", "tool")
                        .put("name", request.toolChoice().toolName());
            }
        }

        applyOptions(body, request);
        // OpenAI 类客户端没有办法标记缓存断点，多轮对话由网关补上，否则每一轮都按全价输入计费
        if (request.messages().size() > 1 || !request.tools().isEmpty()) {
            markCacheable(body.path("system"));
            markCacheable(messagesArr.path(messagesArr.size() - 1).path("content"));
        }
        return body;
    }

    private static void applyOptions(ObjectNode body, CanonicalRequest request) {
        CanonicalRequest.Options options = request.options();
        if (options.responseFormat() != null && options.responseFormat().schema() != null) {
            ObjectNode format = body.withObject("/output_config").putObject("format").put("type", "json_schema");
            format.set("schema", options.responseFormat().schema());
        }
        if (options.reasoningEffort() != null && supportsEffort(request.model())) {
            body.withObject("/output_config").put("effort", switch (options.reasoningEffort()) {
                case "none", "minimal" -> "low";
                case "xhigh" -> supportsXhigh(request.model()) ? "xhigh" : "high";
                default -> options.reasoningEffort();
            });
        }
        if (Boolean.FALSE.equals(options.parallelToolCalls()) && !request.tools().isEmpty()) {
            ObjectNode choice = body.withObject("/tool_choice");
            if (!choice.has("type")) choice.put("type", "auto");
            if (!"none".equals(choice.path("type").asString(""))) choice.put("disable_parallel_tool_use", true);
        }
    }

    private static void markCacheable(JsonNode blocks) {
        if (blocks.path(blocks.size() - 1) instanceof ObjectNode last) {
            last.putObject("cache_control").put("type", "ephemeral");
        }
    }

    /** 老模型的输出上限很低，其余给足，避免长代码被截断。 */
    private static int defaultMaxTokens(String model) {
        return model.contains("claude-3") ? DEFAULT_MAX_TOKENS : 32_000;
    }

    /** Opus 4.5、4.6 及以后的模型才接受 effort（platform.claude.com/docs/en/build-with-claude/effort）。 */
    private static boolean supportsEffort(String model) {
        return version(model) >= 406 || model.contains("opus-4-5");
    }

    private static boolean supportsXhigh(String model) {
        return version(model) >= 407;
    }

    /** claude-opus-4-7 → 407；识别不出时按不支持处理。 */
    private static int version(String model) {
        Matcher m = MODEL_VERSION.matcher(model);
        return m.find() ? Integer.parseInt(m.group(1)) * 100 + (m.group(2) == null ? 0 : Integer.parseInt(m.group(2))) : 0;
    }

    // ---------- IR 解码：Anthropic Messages 非流式响应 → CanonicalResponse ----------

    @Override
    public CanonicalResponse decodeResponse(JsonNode node, String externalModel) {
        String id = node.path("id").asString("");
        if (id.isEmpty()) id = "msg_" + shortId();
        List<ContentPart> parts = new ArrayList<>();
        boolean hasTools = false;
        for (JsonNode block : node.path("content")) {
            String type = block.path("type").asString("");
            switch (type) {
                case "thinking" -> {
                    String thinking = block.path("thinking").asString("");
                    if (!thinking.isEmpty()) parts.add(new ContentPart.ReasoningPart(thinking));
                }
                case "text" -> {
                    String text = block.path("text").asString("");
                    if (!text.isEmpty()) parts.add(new ContentPart.TextPart(text));
                }
                case "tool_use" -> {
                    hasTools = true;
                    String tcId = block.path("id").asString("");
                    if (tcId.isEmpty()) tcId = "toolu_" + shortId();
                    String name = block.path("name").asString("");
                    JsonNode input = block.path("input").isObject()
                            ? block.get("input") : JsonNodeFactory.instance.objectNode();
                    parts.add(new ContentPart.ToolCallPart(tcId, name, input));
                }
                default -> {}
            }
        }
        Usage usage = new Usage();
        readUsage(node, usage);
        StopReason stopReason = mapAnthropicStopReason(node.path("stop_reason").asString(""), hasTools);
        return new CanonicalResponse(id, externalModel, parts, stopReason, CanonicalUsage.from(usage, 0));
    }

    // ---------- IR 编码：CanonicalResponse → Anthropic Messages 非流式响应 ----------

    @Override
    public ObjectNode encodeResponse(CanonicalResponse response) {
        ObjectNode root = JsonNodeFactory.instance.objectNode()
                .put("id", response.id() != null && !response.id().isEmpty() ? response.id() : "msg_" + shortId())
                .put("type", "message")
                .put("role", "assistant")
                .put("model", response.model());

        ArrayNode contentArr = root.putArray("content");
        for (ContentPart part : response.content()) {
            switch (part) {
                case ContentPart.ReasoningPart r -> {
                    if (!r.text().isEmpty()) {
                        contentArr.addObject().put("type", "thinking").put("thinking", r.text())
                                .put("signature", FOREIGN_SIGNATURE);
                    }
                }
                case ContentPart.TextPart t -> {
                    if (!t.text().isEmpty()) {
                        contentArr.addObject().put("type", "text").put("text", t.text());
                    }
                }
                case ContentPart.ToolCallPart tc -> {
                    ObjectNode block = contentArr.addObject()
                            .put("type", "tool_use")
                            .put("id", tc.id() != null && !tc.id().isEmpty() ? tc.id() : "toolu_" + shortId())
                            .put("name", tc.name());
                    block.set("input", tc.arguments() != null && tc.arguments().isObject()
                            ? tc.arguments() : JsonNodeFactory.instance.objectNode());
                }
                default -> {}
            }
        }
        if (contentArr.isEmpty()) {
            contentArr.addObject().put("type", "text").put("text", "");
        }

        root.put("stop_reason", toAnthropicStopReason(response.stopReason()));
        root.putNull("stop_sequence");

        CanonicalUsage u = response.usage();
        ObjectNode usageNode = root.putObject("usage")
                .put("input_tokens", u.inputTokens())
                .put("output_tokens", u.outputTokens());
        if (u.cacheReadTokens() > 0) usageNode.put("cache_read_input_tokens", u.cacheReadTokens());
        if (u.cacheWriteTokens() > 0) usageNode.put("cache_creation_input_tokens", u.cacheWriteTokens());
        return root;
    }

    // ---------- IR 流式解码与编码 ----------

    @Override
    public StreamDecoder newStreamDecoder(String externalModel) {
        return new AnthropicStreamDecoder(externalModel);
    }

    @Override
    public StreamEncoder newStreamEncoder(String externalModel) {
        return new AnthropicStreamEncoder(externalModel);
    }

    private final class AnthropicStreamDecoder implements StreamDecoder {
        private final String externalModel;
        private final Usage cumulativeUsage = new Usage();
        private final Map<Integer, ToolMeta> blockTools = new HashMap<>();
        private int nextToolIndex;
        private boolean finished;
        private boolean sawToolCalls;

        private record ToolMeta(int toolIndex, String id, String name) {}

        private AnthropicStreamDecoder(String externalModel) {
            this.externalModel = externalModel;
        }

        @Override
        public List<CanonicalStreamEvent> decode(JsonNode event) {
            List<CanonicalStreamEvent> out = new ArrayList<>();
            String type = event.path("type").asString("");
            switch (type) {
                case "message_start" -> {
                    String id = event.path("message").path("id").asString("");
                    if (id.isEmpty()) id = "msg_" + shortId();
                    out.add(new CanonicalStreamEvent.MessageStart(id, externalModel));
                    readUsage(event, cumulativeUsage);
                    if (event.path("message").path("usage").isObject()) {
                        out.add(new CanonicalStreamEvent.UsageDelta(CanonicalUsage.from(cumulativeUsage, 0)));
                    }
                }
                case "content_block_start" -> {
                    int blockIdx = event.path("index").asInt(0);
                    JsonNode cb = event.path("content_block");
                    if ("tool_use".equals(cb.path("type").asString(""))) {
                        sawToolCalls = true;
                        String id = cb.path("id").asString("");
                        if (id.isEmpty()) id = "toolu_" + shortId();
                        String name = cb.path("name").asString("");
                        int toolIdx = nextToolIndex++;
                        blockTools.put(blockIdx, new ToolMeta(toolIdx, id, name));
                        out.add(new CanonicalStreamEvent.ToolCallStart(toolIdx, id, name));
                    }
                }
                case "content_block_delta" -> {
                    int blockIdx = event.path("index").asInt(0);
                    JsonNode delta = event.path("delta");
                    String deltaType = delta.path("type").asString("");
                    switch (deltaType) {
                        case "text_delta" -> {
                            String text = delta.path("text").asString("");
                            if (!text.isEmpty()) out.add(new CanonicalStreamEvent.TextDelta(text));
                        }
                        case "thinking_delta" -> {
                            String thinking = delta.path("thinking").asString("");
                            if (!thinking.isEmpty()) out.add(new CanonicalStreamEvent.ReasoningDelta(thinking));
                        }
                        case "input_json_delta" -> {
                            String partial = delta.path("partial_json").asString("");
                            ToolMeta meta = blockTools.get(blockIdx);
                            if (meta != null && !partial.isEmpty()) {
                                out.add(new CanonicalStreamEvent.ToolCallArgsDelta(
                                        meta.toolIndex(), meta.id(), meta.name(), partial));
                            }
                        }
                        default -> {}
                    }
                }
                case "message_delta" -> {
                    readUsage(event, cumulativeUsage);
                    if (event.path("usage").isObject()) {
                        out.add(new CanonicalStreamEvent.UsageDelta(CanonicalUsage.from(cumulativeUsage, 0)));
                    }
                    String stop = event.path("delta").path("stop_reason").asString("");
                    if (!stop.isEmpty() && !finished) {
                        finished = true;
                        out.add(new CanonicalStreamEvent.MessageEnd(mapAnthropicStopReason(stop, sawToolCalls)));
                    }
                }
                case "message_stop" -> {
                    if (!finished) {
                        finished = true;
                        out.add(new CanonicalStreamEvent.MessageEnd(sawToolCalls ? StopReason.TOOL_CALLS : StopReason.STOP));
                    }
                }
                default -> {}
            }
            return out;
        }
    }

    private static final class AnthropicStreamEncoder implements StreamEncoder {
        private enum OpenKind { NONE, THINKING, TEXT, TOOL }

        private final String externalModel;
        private String id = "msg_" + shortId();
        private boolean started;
        private boolean stopped;
        private OpenKind openKind = OpenKind.NONE;
        private int openBlockIndex = -1;
        private int openToolIndex = -1;
        private int nextBlockIndex;
        private StopReason stopReason = StopReason.STOP;
        private CanonicalUsage lastUsage = CanonicalUsage.EMPTY;

        private AnthropicStreamEncoder(String externalModel) {
            this.externalModel = externalModel;
        }

        @Override
        public List<String> encode(CanonicalStreamEvent event) {
            List<String> frames = new ArrayList<>();
            switch (event) {
                case CanonicalStreamEvent.MessageStart start -> {
                    if (start.id() != null && !start.id().isEmpty()) this.id = start.id();
                    ensureStarted(frames);
                }
                case CanonicalStreamEvent.ReasoningDelta delta -> {
                    if (delta.text().isEmpty()) break;
                    ensureStarted(frames);
                    if (openKind != OpenKind.THINKING) {
                        closeCurrentBlock(frames);
                        openBlockIndex = nextBlockIndex++;
                        openKind = OpenKind.THINKING;
                        ObjectNode start = JsonNodeFactory.instance.objectNode()
                                .put("type", "content_block_start")
                                .put("index", openBlockIndex);
                        start.putObject("content_block").put("type", "thinking").put("thinking", "");
                        frames.add(sse("content_block_start", start));
                    }
                    ObjectNode d = JsonNodeFactory.instance.objectNode()
                            .put("type", "content_block_delta")
                            .put("index", openBlockIndex);
                    d.putObject("delta").put("type", "thinking_delta").put("thinking", delta.text());
                    frames.add(sse("content_block_delta", d));
                }
                case CanonicalStreamEvent.TextDelta delta -> {
                    if (delta.text().isEmpty()) break;
                    ensureStarted(frames);
                    if (openKind != OpenKind.TEXT) {
                        closeCurrentBlock(frames);
                        openBlockIndex = nextBlockIndex++;
                        openKind = OpenKind.TEXT;
                        ObjectNode start = JsonNodeFactory.instance.objectNode()
                                .put("type", "content_block_start")
                                .put("index", openBlockIndex);
                        start.putObject("content_block").put("type", "text").put("text", "");
                        frames.add(sse("content_block_start", start));
                    }
                    ObjectNode d = JsonNodeFactory.instance.objectNode()
                            .put("type", "content_block_delta")
                            .put("index", openBlockIndex);
                    d.putObject("delta").put("type", "text_delta").put("text", delta.text());
                    frames.add(sse("content_block_delta", d));
                }
                case CanonicalStreamEvent.ToolCallStart tc -> {
                    ensureStarted(frames);
                    closeCurrentBlock(frames);
                    openBlockIndex = nextBlockIndex++;
                    openToolIndex = tc.index();
                    openKind = OpenKind.TOOL;
                    ObjectNode start = JsonNodeFactory.instance.objectNode()
                            .put("type", "content_block_start")
                            .put("index", openBlockIndex);
                    ObjectNode block = start.putObject("content_block")
                            .put("type", "tool_use")
                            .put("id", tc.id() != null && !tc.id().isEmpty() ? tc.id() : "toolu_" + shortId())
                            .put("name", tc.name());
                    block.putObject("input");
                    frames.add(sse("content_block_start", start));
                }
                case CanonicalStreamEvent.ToolCallArgsDelta delta -> {
                    if (delta.argumentsDelta().isEmpty()) break;
                    ensureStarted(frames);
                    if (openKind != OpenKind.TOOL || openToolIndex != delta.index()) {
                        closeCurrentBlock(frames);
                        openBlockIndex = nextBlockIndex++;
                        openToolIndex = delta.index();
                        openKind = OpenKind.TOOL;
                        ObjectNode start = JsonNodeFactory.instance.objectNode()
                                .put("type", "content_block_start")
                                .put("index", openBlockIndex);
                        ObjectNode block = start.putObject("content_block")
                                .put("type", "tool_use")
                                .put("id", delta.id() != null && !delta.id().isEmpty() ? delta.id() : "toolu_" + shortId())
                                .put("name", delta.name());
                        block.putObject("input");
                        frames.add(sse("content_block_start", start));
                    }
                    ObjectNode d = JsonNodeFactory.instance.objectNode()
                            .put("type", "content_block_delta")
                            .put("index", openBlockIndex);
                    d.putObject("delta").put("type", "input_json_delta").put("partial_json", delta.argumentsDelta());
                    frames.add(sse("content_block_delta", d));
                }
                case CanonicalStreamEvent.ToolCallComplete tc -> {
                    ensureStarted(frames);
                    closeCurrentBlock(frames);
                    int idx = nextBlockIndex++;
                    ObjectNode start = JsonNodeFactory.instance.objectNode()
                            .put("type", "content_block_start")
                            .put("index", idx);
                    ObjectNode block = start.putObject("content_block")
                            .put("type", "tool_use")
                            .put("id", tc.id() != null && !tc.id().isEmpty() ? tc.id() : "toolu_" + shortId())
                            .put("name", tc.name());
                    block.putObject("input");
                    frames.add(sse("content_block_start", start));

                    String argsJson = tc.arguments() == null || tc.arguments().isNull() ? "{}" : tc.arguments().toString();
                    ObjectNode d = JsonNodeFactory.instance.objectNode()
                            .put("type", "content_block_delta")
                            .put("index", idx);
                    d.putObject("delta").put("type", "input_json_delta").put("partial_json", argsJson);
                    frames.add(sse("content_block_delta", d));

                    ObjectNode stop = JsonNodeFactory.instance.objectNode()
                            .put("type", "content_block_stop")
                            .put("index", idx);
                    frames.add(sse("content_block_stop", stop));
                }
                case CanonicalStreamEvent.UsageDelta usage -> this.lastUsage = usage.usage();
                case CanonicalStreamEvent.MessageEnd end -> this.stopReason = end.stopReason();
            }
            return frames;
        }

        @Override
        public List<String> finish() {
            if (stopped) return List.of();
            List<String> frames = new ArrayList<>();
            ensureStarted(frames);
            closeCurrentBlock(frames);

            ObjectNode msgDelta = JsonNodeFactory.instance.objectNode().put("type", "message_delta");
            msgDelta.putObject("delta")
                    .put("stop_reason", toAnthropicStopReason(stopReason))
                    .putNull("stop_sequence");
            ObjectNode u = msgDelta.putObject("usage")
                    .put("input_tokens", lastUsage.inputTokens())
                    .put("output_tokens", lastUsage.outputTokens());
            if (lastUsage.cacheReadTokens() > 0) u.put("cache_read_input_tokens", lastUsage.cacheReadTokens());
            if (lastUsage.cacheWriteTokens() > 0) u.put("cache_creation_input_tokens", lastUsage.cacheWriteTokens());
            frames.add(sse("message_delta", msgDelta));

            frames.add(sse("message_stop", JsonNodeFactory.instance.objectNode().put("type", "message_stop")));
            stopped = true;
            return frames;
        }

        private void ensureStarted(List<String> frames) {
            if (started) return;
            started = true;
            ObjectNode root = JsonNodeFactory.instance.objectNode().put("type", "message_start");
            ObjectNode msg = root.putObject("message")
                    .put("id", id)
                    .put("type", "message")
                    .put("role", "assistant")
                    .put("model", externalModel);
            msg.putArray("content");
            msg.putNull("stop_reason");
            msg.putNull("stop_sequence");
            msg.putObject("usage")
                    .put("input_tokens", lastUsage.inputTokens())
                    .put("output_tokens", 0);
            frames.add(sse("message_start", root));
        }

        private void closeCurrentBlock(List<String> frames) {
            if (openKind == OpenKind.NONE) return;
            if (openKind == OpenKind.THINKING) {
                // 客户端只会回传带签名的思考块，DeepSeek 等上游下一轮又必须拿到它
                ObjectNode signed = JsonNodeFactory.instance.objectNode()
                        .put("type", "content_block_delta").put("index", openBlockIndex);
                signed.putObject("delta").put("type", "signature_delta").put("signature", FOREIGN_SIGNATURE);
                frames.add(sse("content_block_delta", signed));
            }
            ObjectNode stop = JsonNodeFactory.instance.objectNode()
                    .put("type", "content_block_stop")
                    .put("index", openBlockIndex);
            frames.add(sse("content_block_stop", stop));
            openKind = OpenKind.NONE;
            openBlockIndex = -1;
            openToolIndex = -1;
        }

        private static String sse(String event, ObjectNode data) {
            return "event: " + event + "\ndata: " + data + "\n\n";
        }
    }

    // ---------- 辅助方法 ----------

    private static List<ContentPart> decodeContentBlocks(JsonNode content) {
        List<ContentPart> parts = new ArrayList<>();
        if (content == null || content.isNull()) return parts;
        if (content.isString()) {
            parts.add(new ContentPart.TextPart(content.asString("")));
            return parts;
        }
        if (content.isArray()) {
            for (JsonNode b : content) {
                String type = b.path("type").asString("");
                switch (type) {
                    case "text" -> parts.add(new ContentPart.TextPart(b.path("text").asString("")));
                    case "thinking" -> parts.add(new ContentPart.ReasoningPart(b.path("thinking").asString("")));
                    case "image" -> {
                        JsonNode src = b.path("source");
                        String srcType = src.path("type").asString("");
                        if ("base64".equals(srcType)) {
                            parts.add(new ContentPart.ImagePart(
                                    src.path("media_type").asString("image/png"),
                                    src.path("data").asString(""), null));
                        } else if ("url".equals(srcType)) {
                            parts.add(new ContentPart.ImagePart(null, null, src.path("url").asString("")));
                        }
                    }
                    case "tool_use" -> {
                        String id = b.path("id").asString("");
                        String name = b.path("name").asString("");
                        JsonNode input = b.path("input").isObject()
                                ? b.get("input") : JsonNodeFactory.instance.objectNode();
                        parts.add(new ContentPart.ToolCallPart(id, name, input));
                    }
                    case "tool_result" -> {
                        String id = b.path("tool_use_id").asString("");
                        boolean isError = b.path("is_error").asBoolean(false);
                        parts.add(new ContentPart.ToolResultPart(id, null, decodeContentBlocks(b.get("content")), isError));
                    }
                    case "document" -> parts.add(decodeDocument(b));
                    case "tool_reference" -> parts.add(new ContentPart.TextPart(
                            "Tool available: " + b.path("tool_name").asString("")));
                    default -> {}
                }
            }
        }
        return parts;
    }

    private static ContentPart decodeDocument(JsonNode block) {
        JsonNode src = block.path("source");
        String title = block.path("title").asString(null);
        return switch (src.path("type").asString("")) {
            case "base64" -> new ContentPart.FilePart(src.path("media_type").asString("application/pdf"),
                    src.path("data").asString(""), null, title);
            case "url" -> new ContentPart.FilePart("application/pdf", null, src.path("url").asString(""), title);
            case "text" -> new ContentPart.TextPart(src.path("data").asString(""));
            default -> throw MediaParts.unsupported("documents with source type " + src.path("type").asString(""));
        };
    }

    private static ObjectNode encodeDocument(ContentPart.FilePart file) {
        if (!"application/pdf".equals(file.mimeType())) throw MediaParts.unsupported("files of type " + file.mimeType());
        ObjectNode node = JsonNodeFactory.instance.objectNode().put("type", "document");
        if (file.filename() != null) node.put("title", file.filename());
        ObjectNode source = node.putObject("source");
        if (file.url() != null) source.put("type", "url").put("url", file.url());
        else source.put("type", "base64").put("media_type", file.mimeType()).put("data", file.base64Data());
        return node;
    }

    private static List<ObjectNode> encodeAnthropicBlocks(List<ContentPart> parts) {
        List<ObjectNode> blocks = new ArrayList<>();
        for (ContentPart part : parts) {
            switch (part) {
                case ContentPart.TextPart t -> {
                    // Anthropic 不接受空文本块
                    if (!t.text().isBlank()) {
                        blocks.add(JsonNodeFactory.instance.objectNode().put("type", "text").put("text", t.text()));
                    }
                }
                case ContentPart.ReasoningPart ignored -> {
                    // 历史推理过程不带签名不回灌 Anthropic
                }
                case ContentPart.ImagePart img -> {
                    if (img.base64Data() != null && !img.base64Data().isEmpty()) {
                        ObjectNode node = JsonNodeFactory.instance.objectNode().put("type", "image");
                        node.putObject("source")
                                .put("type", "base64")
                                .put("media_type", img.mimeType() != null && !img.mimeType().isEmpty() ? img.mimeType() : "image/png")
                                .put("data", img.base64Data());
                        blocks.add(node);
                    } else if (img.url() != null && !img.url().isEmpty()) {
                        ObjectNode node = JsonNodeFactory.instance.objectNode().put("type", "image");
                        node.putObject("source").put("type", "url").put("url", img.url());
                        blocks.add(node);
                    }
                }
                case ContentPart.FilePart file -> blocks.add(encodeDocument(file));
                case ContentPart.ToolCallPart tc -> {
                    ObjectNode node = JsonNodeFactory.instance.objectNode()
                            .put("type", "tool_use")
                            .put("id", ToolCallIds.forUpstream(tc.id()))
                            .put("name", tc.name());
                    node.set("input", tc.arguments() != null && tc.arguments().isObject()
                            ? tc.arguments() : JsonNodeFactory.instance.objectNode());
                    blocks.add(node);
                }
                case ContentPart.ToolResultPart tr -> {
                    ObjectNode node = JsonNodeFactory.instance.objectNode()
                            .put("type", "tool_result")
                            .put("tool_use_id", ToolCallIds.forUpstream(tr.toolCallId()));
                    if (tr.media().isEmpty()) node.put("content", tr.text());
                    else encodeAnthropicBlocks(tr.content()).forEach(node.withArray("/content")::add);
                    if (tr.isError()) node.put("is_error", true);
                    blocks.add(node);
                }
            }
        }
        return blocks;
    }

    private static CanonicalToolChoice decodeToolChoice(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        return switch (node.path("type").asString("")) {
            case "auto" -> CanonicalToolChoice.auto();
            case "any" -> CanonicalToolChoice.required();
            case "none" -> CanonicalToolChoice.none();
            case "tool" -> {
                String name = node.path("name").asString("");
                yield name.isEmpty() ? null : CanonicalToolChoice.specific(name);
            }
            default -> null;
        };
    }

    private static StopReason mapAnthropicStopReason(String reason, boolean hasTools) {
        if (hasTools && ("tool_use".equals(reason) || reason == null || reason.isEmpty())) {
            return StopReason.TOOL_CALLS;
        }
        return switch (reason == null ? "" : reason) {
            case "max_tokens", "model_context_window_exceeded" -> StopReason.LENGTH;
            case "refusal" -> StopReason.CONTENT_FILTER;
            case "tool_use" -> StopReason.TOOL_CALLS;
            case "end_turn", "stop_sequence", "" -> StopReason.STOP;
            default -> StopReason.OTHER;
        };
    }

    private static String toAnthropicStopReason(StopReason reason) {
        return switch (reason == null ? StopReason.STOP : reason) {
            case STOP, OTHER -> "end_turn";
            case CONTENT_FILTER -> "refusal";
            case LENGTH -> "max_tokens";
            case TOOL_CALLS -> "tool_use";
        };
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
