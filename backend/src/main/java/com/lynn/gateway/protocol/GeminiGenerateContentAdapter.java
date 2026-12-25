package com.lynn.gateway.protocol;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.CanonicalTool;
import com.lynn.gateway.protocol.ir.CanonicalUsage;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import com.lynn.gateway.protocol.ir.StreamDecoder;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Google Gemini 原生 GenerateContent API 协议适配器（默认 Base URL {@code https://generativelanguage.googleapis.com}）。
 *
 * <ul>
 *   <li>非流式：{@code POST /v1beta/models/{model}:generateContent}</li>
 *   <li>流式：{@code POST /v1beta/models/{model}:streamGenerateContent?alt=sse}</li>
 *   <li>认证：请求头 {@code x-goog-api-key}（绝不拼在 query string 避免密钥泄漏至日志）</li>
 *   <li>模型列表：{@code GET /v1beta/models}，自动剥离 {@code models/} 前缀</li>
 * </ul>
 */
@Component
public class GeminiGenerateContentAdapter implements ProtocolAdapter {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String MODELS_PREFIX = "models/";
    /** 3 之前的模型：不校验思考签名，也不认 thinkingLevel。 */
    private static final Pattern LEGACY_MODEL = Pattern.compile("gemini-[12](\\.|-)");
    /** 历史里的调用来自其他模型、没有签名时，官方允许的占位值。 */
    private static final String PLACEHOLDER_SIGNATURE = "skip_thought_signature_validator";

    @Override
    public Protocol protocol() {
        return Protocol.GEMINI;
    }

    @Override
    public String path() {
        return "/v1beta/models/{model}:generateContent";
    }

    @Override
    public String upstreamPath(String upstreamModel, boolean stream) {
        String cleanModel = stripModelsPrefix(upstreamModel);
        String encoded = URLEncoder.encode(cleanModel, StandardCharsets.UTF_8).replace("+", "%20");
        return stream
                ? "/v1beta/models/" + encoded + ":streamGenerateContent?alt=sse"
                : "/v1beta/models/" + encoded + ":generateContent";
    }

    @Override
    public String clientKey(HttpServletRequest request) {
        if (request == null) return null;
        String key = request.getHeader("x-goog-api-key");
        return key != null ? key.trim() : ProtocolAdapter.bearerToken(request);
    }

    @Override
    public ObjectNode probeBody(String upstreamModel) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        ArrayNode contents = body.putArray("contents");
        ObjectNode user = contents.addObject().put("role", "user");
        user.putArray("parts").addObject().put("text", "ping");
        body.putObject("generationConfig").put("maxOutputTokens", 16);
        return body;
    }

    @Override
    public void applyUpstreamHeaders(HttpRequest.Builder upstream, String upstreamKey, HttpServletRequest client) {
        upstream.header("x-goog-api-key", upstreamKey);
    }

    @Override
    public String conversationPrefix(ObjectNode body) {
        return body.path("systemInstruction").toString() + body.path("contents").path(0).toString();
    }

    @Override
    public String modelsPath() {
        return "/v1beta/models";
    }

    /** 解析 Gemini GET /v1beta/models 响应：保留支持 generateContent 或 embedContent 的模型并剥离 {@code models/} 前缀。 */
    @Override
    public List<String> parseModelIds(JsonNode body) {
        List<String> ids = new ArrayList<>();
        JsonNode models = body.path("models");
        if (models.isArray() && !models.isEmpty()) {
            for (JsonNode m : models) {
                if (!supportsGenerateContent(m)) continue;
                String name = m.path("name").asString("");
                if (!name.isEmpty()) {
                    ids.add(stripModelsPrefix(name));
                }
            }
            return ids;
        }
        // 兼容少数反代返回 OpenAI 格式
        return ProtocolAdapter.super.parseModelIds(body);
    }

    /**
     * 解析 Gemini {@code usageMetadata}：
     * <ul>
     *   <li>{@code cachedContentTokenCount} → 网关缓存读 token</li>
     *   <li>{@code promptTokenCount} 包含缓存读，扣减后为未命中缓存的输入 token</li>
     *   <li>{@code thoughtsTokenCount} 按输出计费口径并入 {@code usage.output}</li>
     * </ul>
     */
    @Override
    public void readUsage(JsonNode node, Usage usage) {
        JsonNode u = node.path("usageMetadata");
        if (!u.isObject()) return;
        long cached = u.path("cachedContentTokenCount").asLong(0);
        if (u.path("promptTokenCount").isNumber()) {
            usage.cacheRead = Math.max(0, cached);
            usage.input = Math.max(0, u.get("promptTokenCount").asLong(0) - usage.cacheRead);
        } else if (u.path("cachedContentTokenCount").isNumber()) {
            usage.cacheRead = Math.max(0, cached);
        }
        if (u.path("candidatesTokenCount").isNumber() || u.path("thoughtsTokenCount").isNumber()) {
            long candidates = Math.max(0, u.path("candidatesTokenCount").asLong(0));
            long thoughts = Math.max(0, u.path("thoughtsTokenCount").asLong(0));
            usage.output = candidates + thoughts;
        }
        usage.cacheWrite = 0;
    }

    private CanonicalUsage readCanonicalUsage(JsonNode node) {
        JsonNode u = node.path("usageMetadata");
        if (!u.isObject()) return CanonicalUsage.EMPTY;
        Usage usage = new Usage();
        readUsage(node, usage);
        long thoughts = Math.max(0, u.path("thoughtsTokenCount").asLong(0));
        return CanonicalUsage.from(usage, thoughts);
    }

    @Override
    public String errorBody(String type, String message) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.putObject("error").put("status", type).put("message", message);
        return root.toString();
    }

    @Override
    public String extractErrorMessage(byte[] body) {
        if (body == null || body.length == 0) return "upstream returned an error";
        String raw = new String(body, StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) return "upstream returned an error";
        try {
            JsonNode root = JSON.readTree(raw);
            JsonNode err = root.isArray() && !root.isEmpty() ? root.get(0).path("error") : root.path("error");
            if (err.isObject()) {
                String status = err.path("status").asString("");
                String msg = err.path("message").asString("");
                if (!status.isEmpty() && !msg.isEmpty()) return "[" + status + "] " + msg;
                if (!msg.isEmpty()) return msg;
            }
        } catch (JacksonException ignored) {
            // 非 JSON 错误体原样返回
        }
        return raw;
    }

    // ---------- IR 编码：CanonicalRequest → Gemini GenerateContent 请求 ----------

    @Override
    public ObjectNode encodeRequest(CanonicalRequest request) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();

        String systemText = request.joinedSystemText();
        if (!systemText.isEmpty()) {
            ObjectNode sys = body.putObject("systemInstruction");
            sys.putArray("parts").addObject().put("text", systemText);
        }

        Map<String, String> toolCallNames = request.toolCallNames();
        boolean needsSignature = !LEGACY_MODEL.matcher(request.model()).find();
        ArrayNode contents = body.putArray("contents");
        String lastRole = null;
        ArrayNode lastParts = null;
        List<ObjectNode> toolMedia = new ArrayList<>();

        for (CanonicalMessage msg : request.messages()) {
            // 中途的系统提醒没有对应角色，按 user 内容发送
            String geminiRole = msg.role() == CanonicalMessage.Role.ASSISTANT ? "model" : "user";
            boolean onlyToolResults = msg.parts().stream().allMatch(ContentPart.ToolResultPart.class::isInstance);
            if (!toolMedia.isEmpty() && !onlyToolResults) {
                // 并行调用的结果必须连续，图片等到全部结果之后再放
                toolMedia.forEach(lastParts::add);
                toolMedia.clear();
            }
            List<ObjectNode> encodedParts = encodeMessageParts(msg, toolCallNames, needsSignature, toolMedia);
            if (encodedParts.isEmpty()) continue;

            // Gemini 要求连续同角色消息（如多路并行 tool_result）合并在同一 content 项的 parts 内
            if (!geminiRole.equals(lastRole)) {
                lastParts = contents.addObject().put("role", geminiRole).putArray("parts");
                lastRole = geminiRole;
            }
            encodedParts.forEach(lastParts::add);
            if (!onlyToolResults) {
                toolMedia.forEach(lastParts::add);
                toolMedia.clear();
            }
        }
        if (!toolMedia.isEmpty()) toolMedia.forEach(lastParts::add);

        if (contents.isEmpty()) {
            contents.addObject().put("role", "user").putArray("parts").addObject().put("text", "");
        }

        ObjectNode genConfig = encodeGenerationConfig(request);
        if (genConfig != null) {
            body.set("generationConfig", genConfig);
        }

        if (!request.tools().isEmpty()) {
            ArrayNode toolsArr = body.putArray("tools");
            ArrayNode decls = toolsArr.addObject().putArray("functionDeclarations");
            for (CanonicalTool tool : request.tools()) {
                ObjectNode fn = decls.addObject().put("name", tool.name());
                if (tool.description() != null && !tool.description().isEmpty()) {
                    fn.put("description", tool.description());
                }
                if (tool.parametersSchema() != null && !tool.parametersSchema().isNull()) {
                    fn.set("parametersJsonSchema", tool.parametersSchema());
                }
            }
        }

        if (request.toolChoice() != null) {
            ObjectNode fcConfig = body.putObject("toolConfig").putObject("functionCallingConfig");
            switch (request.toolChoice().mode()) {
                case AUTO -> fcConfig.put("mode", "AUTO");
                case NONE -> fcConfig.put("mode", "NONE");
                case REQUIRED -> fcConfig.put("mode", "ANY");
                case SPECIFIC -> {
                    fcConfig.put("mode", "ANY");
                    if (request.toolChoice().toolName() != null && !request.toolChoice().toolName().isEmpty()) {
                        fcConfig.putArray("allowedFunctionNames").add(request.toolChoice().toolName());
                    }
                }
            }
        }

        return body;
    }

    // ---------- IR 解码：Gemini GenerateContent 非流式响应 → CanonicalResponse ----------

    @Override
    public CanonicalResponse decodeResponse(JsonNode node, String externalModel) {
        String id = node.path("responseId").asString("");
        if (id.isEmpty()) id = "gemini-" + shortId();

        List<ContentPart> parts = new ArrayList<>();
        boolean hasToolCalls = false;
        String finishReason = "";

        JsonNode candidate = node.path("candidates").path(0);
        if (candidate.isObject()) {
            finishReason = candidate.path("finishReason").asString("");
            for (JsonNode part : candidate.path("content").path("parts")) {
                if (!part.isObject()) continue;
                if (part.path("thought").asBoolean(false) && part.has("text")) {
                    String thought = part.path("text").asString("");
                    if (!thought.isEmpty()) parts.add(new ContentPart.ReasoningPart(thought));
                } else if (part.has("text")) {
                    String text = part.path("text").asString("");
                    if (!text.isEmpty()) parts.add(new ContentPart.TextPart(text));
                } else if (part.path("functionCall").isObject()) {
                    hasToolCalls = true;
                    JsonNode fc = part.get("functionCall");
                    String callId = callId(part);
                    String name = fc.path("name").asString("");
                    JsonNode args = fc.path("args").isObject()
                            ? fc.get("args") : JsonNodeFactory.instance.objectNode();
                    parts.add(new ContentPart.ToolCallPart(callId, name, args));
                }
            }
        }

        if (!candidate.isObject() && node.path("promptFeedback").has("blockReason")) finishReason = "SAFETY";
        StopReason stopReason = mapGeminiFinishReason(finishReason, hasToolCalls);
        return new CanonicalResponse(id, externalModel, parts, stopReason, readCanonicalUsage(node));
    }

    // ---------- IR 流式解码：Gemini SSE chunk → CanonicalStreamEvent ----------

    @Override
    public StreamDecoder newStreamDecoder(String externalModel) {
        return new GeminiStreamDecoder(externalModel);
    }

    private final class GeminiStreamDecoder implements StreamDecoder {
        private final String externalModel;
        private boolean started;
        private boolean finished;
        private boolean sawToolCalls;
        private int toolIndex;

        private GeminiStreamDecoder(String externalModel) {
            this.externalModel = externalModel;
        }

        @Override
        public List<CanonicalStreamEvent> decode(JsonNode event) {
            List<CanonicalStreamEvent> out = new ArrayList<>();
            if (!started) {
                String id = event.path("responseId").asString("");
                if (id.isEmpty()) id = "gemini-" + shortId();
                out.add(new CanonicalStreamEvent.MessageStart(id, externalModel));
                started = true;
            }

            String finishReason = "";
            JsonNode candidate = event.path("candidates").path(0);
            if (candidate.isObject()) {
                for (JsonNode part : candidate.path("content").path("parts")) {
                    if (!part.isObject()) continue;
                    if (part.path("thought").asBoolean(false) && part.has("text")) {
                        String thought = part.path("text").asString("");
                        if (!thought.isEmpty()) out.add(new CanonicalStreamEvent.ReasoningDelta(thought));
                    } else if (part.has("text")) {
                        String text = part.path("text").asString("");
                        if (!text.isEmpty()) out.add(new CanonicalStreamEvent.TextDelta(text));
                    } else if (part.path("functionCall").isObject()) {
                        sawToolCalls = true;
                        JsonNode fc = part.get("functionCall");
                        String callId = callId(part);
                        String name = fc.path("name").asString("");
                        JsonNode args = fc.path("args").isObject()
                                ? fc.get("args") : JsonNodeFactory.instance.objectNode();
                        out.add(new CanonicalStreamEvent.ToolCallComplete(toolIndex++, callId, name, args));
                    }
                }
                finishReason = candidate.path("finishReason").asString("");
            }

            // 先发 UsageDelta 再发 MessageEnd，确保下游流编码器收尾时已有最终用量
            if (event.path("usageMetadata").isObject()) {
                out.add(new CanonicalStreamEvent.UsageDelta(readCanonicalUsage(event)));
            }

            // 提示词被拦截时没有 candidates，也就没有 finishReason
            if (finishReason.isEmpty() && !event.path("promptFeedback").path("blockReason").asString("").isEmpty()) {
                finishReason = "SAFETY";
            }
            if (!finishReason.isEmpty() && !finished) {
                finished = true;
                out.add(new CanonicalStreamEvent.MessageEnd(mapGeminiFinishReason(finishReason, sawToolCalls)));
            }
            return out;
        }
    }

    // ---------- 辅助方法 ----------

    /** 签名编码进调用 id，由客户端原样带回；并行调用只有第一个带签名。 */
    private static String callId(JsonNode part) {
        String id = part.path("functionCall").path("id").asString("");
        return ToolCallIds.withSignature(id.isEmpty() ? "call_" + shortId() : id, part.path("thoughtSignature").asString(""));
    }

    private static List<ObjectNode> encodeMessageParts(CanonicalMessage msg, Map<String, String> toolCallNames,
                                                       boolean needsSignature, List<ObjectNode> toolMedia) {
        List<ObjectNode> result = new ArrayList<>();
        boolean firstCall = true;
        for (ContentPart part : msg.parts()) {
            switch (part) {
                case ContentPart.TextPart t -> {
                    if (!t.text().isEmpty() || msg.parts().size() == 1) {
                        result.add(JsonNodeFactory.instance.objectNode().put("text", t.text()));
                    }
                }
                case ContentPart.ReasoningPart _ -> {
                    // 不把历史思考过程作为普通文本回灌给 Gemini
                }
                case ContentPart.ImagePart _, ContentPart.FilePart _ -> result.add(encodeMedia(part));
                case ContentPart.ToolCallPart tc -> {
                    ObjectNode node = JsonNodeFactory.instance.objectNode();
                    ObjectNode fc = node.putObject("functionCall").put("name", tc.name());
                    fc.set("args", tc.arguments() != null && tc.arguments().isObject()
                            ? tc.arguments() : JsonNodeFactory.instance.objectNode());
                    String signature = ToolCallIds.signatureOf(tc.id());
                    if (signature == null && firstCall && needsSignature) signature = PLACEHOLDER_SIGNATURE;
                    if (signature != null) node.put("thoughtSignature", signature);
                    firstCall = false;
                    result.add(node);
                }
                case ContentPart.ToolResultPart tr -> {
                    String fnName = tr.name();
                    if (fnName == null || fnName.isEmpty()) fnName = toolCallNames.get(tr.toolCallId());
                    if (fnName == null || fnName.isEmpty()) fnName = "tool";
                    ObjectNode node = JsonNodeFactory.instance.objectNode();
                    node.putObject("functionResponse").put("name", fnName)
                            .set("response", buildFunctionResponseObject(tr.text(), tr.isError()));
                    result.add(node);
                    for (ContentPart media : tr.media()) toolMedia.add(encodeMedia(media));
                }
            }
        }
        return result;
    }

    private static ObjectNode encodeMedia(ContentPart part) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        String mime;
        String data;
        String url;
        if (part instanceof ContentPart.FilePart file) {
            mime = file.mimeType();
            data = file.base64Data();
            url = file.url();
        } else {
            ContentPart.ImagePart img = (ContentPart.ImagePart) part;
            mime = img.mimeType() != null && !img.mimeType().isEmpty() ? img.mimeType() : img.url() != null ? "image/jpeg" : "image/png";
            data = img.base64Data();
            url = img.url();
        }
        if (data != null && !data.isEmpty()) node.putObject("inlineData").put("mimeType", mime).put("data", data);
        else node.putObject("fileData").put("mimeType", mime).put("fileUri", url);
        return node;
    }

    /** Gemini functionResponse.response 必须是 JSON Object（google.protobuf.Struct）。 */
    private static ObjectNode buildFunctionResponseObject(String content, boolean isError) {
        if (isError) {
            return JsonNodeFactory.instance.objectNode().put("error", content);
        }
        if (content != null && content.trim().startsWith("{")) {
            try {
                JsonNode parsed = JSON.readTree(content);
                if (parsed instanceof ObjectNode obj) return obj;
            } catch (JacksonException ignored) {
                // 非合法 JSON 对象时包装为 {"result": "..."}
            }
        }
        return JsonNodeFactory.instance.objectNode().put("result", content == null ? "" : content);
    }

    private static ObjectNode encodeGenerationConfig(CanonicalRequest req) {
        ObjectNode cfg = JsonNodeFactory.instance.objectNode();
        if (req.temperature() != null) cfg.put("temperature", req.temperature());
        if (req.topP() != null) cfg.put("topP", req.topP());
        if (req.maxTokens() != null) cfg.put("maxOutputTokens", req.maxTokens());
        if (!req.stopSequences().isEmpty()) {
            ArrayNode stops = cfg.putArray("stopSequences");
            req.stopSequences().forEach(stops::add);
        }
        CanonicalRequest.ResponseFormat format = req.options().responseFormat();
        if (format != null) {
            cfg.put("responseMimeType", "application/json");
            if (format.schema() != null) cfg.set("responseJsonSchema", format.schema());
        }
        if (req.options().reasoningEffort() != null) {
            applyThinking(cfg.putObject("thinkingConfig"), req.model(), req.options().reasoningEffort());
        }
        return cfg.isEmpty() ? null : cfg;
    }

    /** Gemini 3 起用 thinkingLevel，2.5 用 thinkingBudget，两者混用或用错都会报错。 */
    private static void applyThinking(ObjectNode cfg, String model, String effort) {
        boolean pro = model.contains("pro");
        if (LEGACY_MODEL.matcher(model).find()) {
            cfg.put("thinkingBudget", switch (effort) {
                case "none" -> pro ? 128 : 0; // Pro 不能完全关闭
                case "minimal" -> 512;
                case "low" -> 1024;
                case "medium" -> 8192;
                default -> 24576;
            });
        } else {
            cfg.put("thinkingLevel", switch (effort) {
                case "none", "minimal" -> pro ? "LOW" : "MINIMAL";
                case "low" -> "LOW";
                case "medium" -> model.contains("gemini-3-pro") ? "HIGH" : "MEDIUM";
                default -> "HIGH";
            });
        }
        if (!"none".equals(effort)) cfg.put("includeThoughts", true);
    }

    private static boolean supportsGenerateContent(JsonNode modelNode) {
        JsonNode methods = modelNode.path("supportedGenerationMethods");
        if (!methods.isArray() || methods.isEmpty()) return true;
        for (JsonNode m : methods) {
            String method = m.asString("");
            if ("generateContent".equals(method) || "embedContent".equals(method)) return true;
        }
        return false;
    }

    static String stripModelsPrefix(String name) {
        if (name == null) return "";
        String trimmed = name.trim();
        return trimmed.startsWith(MODELS_PREFIX) ? trimmed.substring(MODELS_PREFIX.length()) : trimmed;
    }

    private static StopReason mapGeminiFinishReason(String reason, boolean hasToolCalls) {
        if (hasToolCalls) return StopReason.TOOL_CALLS;
        return switch (reason == null ? "" : reason) {
            case "STOP", "" -> StopReason.STOP;
            case "MAX_TOKENS" -> StopReason.LENGTH;
            case "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII" -> StopReason.CONTENT_FILTER;
            default -> StopReason.OTHER;
        };
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
