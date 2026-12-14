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
        ArrayNode contents = body.putArray("contents");
        String lastRole = null;
        ArrayNode lastParts = null;

        for (CanonicalMessage msg : request.messages()) {
            if (msg.role() == CanonicalMessage.Role.SYSTEM) continue;
            String geminiRole = msg.role() == CanonicalMessage.Role.ASSISTANT ? "model" : "user";
            List<ObjectNode> encodedParts = encodeMessageParts(msg, toolCallNames);
            if (encodedParts.isEmpty()) continue;

            // Gemini 要求连续同角色消息（如多路并行 tool_result）合并在同一 content 项的 parts 内
            if (geminiRole.equals(lastRole)) {
                encodedParts.forEach(lastParts::add);
            } else {
                ObjectNode contentObj = contents.addObject().put("role", geminiRole);
                ArrayNode partsArr = contentObj.putArray("parts");
                encodedParts.forEach(partsArr::add);
                lastRole = geminiRole;
                lastParts = partsArr;
            }
        }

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
                    fn.set("parameters", sanitizeGeminiSchema(tool.parametersSchema()));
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
                    String callId = fc.path("id").asString("");
                    if (callId.isEmpty()) callId = "call_" + shortId();
                    String name = fc.path("name").asString("");
                    JsonNode args = fc.path("args").isObject()
                            ? fc.get("args") : JsonNodeFactory.instance.objectNode();
                    parts.add(new ContentPart.ToolCallPart(callId, name, args));
                }
            }
        }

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
                        String callId = fc.path("id").asString("");
                        if (callId.isEmpty()) callId = "call_" + shortId();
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

            if (!finishReason.isEmpty() && !finished) {
                finished = true;
                out.add(new CanonicalStreamEvent.MessageEnd(mapGeminiFinishReason(finishReason, sawToolCalls)));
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

    // ---------- 辅助方法 ----------

    private static List<ObjectNode> encodeMessageParts(CanonicalMessage msg, Map<String, String> toolCallNames) {
        List<ObjectNode> result = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            switch (part) {
                case ContentPart.TextPart t -> {
                    if (!t.text().isEmpty() || msg.parts().size() == 1) {
                        result.add(JsonNodeFactory.instance.objectNode().put("text", t.text()));
                    }
                }
                case ContentPart.ReasoningPart ignored -> {
                    // 不把历史思考过程作为普通文本回灌给 Gemini
                }
                case ContentPart.ImagePart img -> {
                    if (img.base64Data() != null && !img.base64Data().isEmpty()) {
                        ObjectNode node = JsonNodeFactory.instance.objectNode();
                        node.putObject("inlineData")
                                .put("mimeType", img.mimeType() != null && !img.mimeType().isEmpty() ? img.mimeType() : "image/png")
                                .put("data", img.base64Data());
                        result.add(node);
                    } else if (img.url() != null && !img.url().isEmpty()) {
                        ObjectNode node = JsonNodeFactory.instance.objectNode();
                        node.putObject("fileData")
                                .put("mimeType", img.mimeType() != null && !img.mimeType().isEmpty() ? img.mimeType() : "image/jpeg")
                                .put("fileUri", img.url());
                        result.add(node);
                    }
                }
                case ContentPart.ToolCallPart tc -> {
                    ObjectNode node = JsonNodeFactory.instance.objectNode();
                    ObjectNode fc = node.putObject("functionCall").put("name", tc.name());
                    fc.set("args", tc.arguments() != null && tc.arguments().isObject()
                            ? tc.arguments() : JsonNodeFactory.instance.objectNode());
                    result.add(node);
                }
                case ContentPart.ToolResultPart tr -> {
                    String fnName = tr.name();
                    if ((fnName == null || fnName.isEmpty()) && tr.toolCallId() != null) {
                        fnName = toolCallNames.get(tr.toolCallId());
                    }
                    if (fnName == null || fnName.isEmpty()) {
                        fnName = tr.toolCallId() != null && !tr.toolCallId().isEmpty() ? tr.toolCallId() : "tool";
                    }
                    ObjectNode node = JsonNodeFactory.instance.objectNode();
                    ObjectNode fr = node.putObject("functionResponse").put("name", fnName);
                    fr.set("response", buildFunctionResponseObject(tr.content(), tr.isError()));
                    result.add(node);
                }
            }
        }
        return result;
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
        return cfg.isEmpty() ? null : cfg;
    }

    /** 清理 Gemini OpenAPI Schema 子集不接受的顶层元数据键（$schema、additionalProperties）。 */
    private static JsonNode sanitizeGeminiSchema(JsonNode schema) {
        if (schema == null || !schema.isObject()) return schema;
        ObjectNode clean = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> e : schema.properties()) {
            String key = e.getKey();
            if ("$schema".equals(key) || "additionalProperties".equals(key)) continue;
            JsonNode val = e.getValue();
            if ("properties".equals(key) && val.isObject()) {
                ObjectNode props = clean.putObject("properties");
                for (Map.Entry<String, JsonNode> prop : val.properties()) {
                    props.set(prop.getKey(), sanitizeGeminiSchema(prop.getValue()));
                }
            } else if ("items".equals(key) && val.isObject()) {
                clean.set("items", sanitizeGeminiSchema(val));
            } else {
                clean.set(key, val);
            }
        }
        return clean;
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
