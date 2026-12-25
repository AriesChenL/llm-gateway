package com.lynn.gateway.protocol;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.ContentPart;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 智谱 GLM BigModel v4 原生协议适配器（默认 Base URL {@code https://open.bigmodel.cn/api/paas/v4}）。
 *
 * <p>专项适配：
 * <ul>
 *   <li>直接拼接 {@code /chat/completions}，绝不拼多余 {@code /v1}</li>
 *   <li>兼容 BigModel v4 缓存 token 统计与 {@code reasoning_content} 思考内容</li>
 *   <li>解析智谱 {@code {"error":{"code":"...","message":"..."}}} 与 {@code {"code":"...","msg":"..."}} 错误体</li>
 *   <li>模型列表拉取使用 {@code /models} 并在官方暂不支持时返回友好说明，不误请求 {@code /v1/models}</li>
 * </ul>
 */
@Component
public class GlmChatAdapter extends AbstractOpenAiChatAdapter {
    /** GLM-5.2 起才认 reasoning_effort。 */
    private static final Pattern EFFORT_MODELS = Pattern.compile("glm-(5\\.[2-9]|[6-9])", Pattern.CASE_INSENSITIVE);

    @Override
    public Protocol protocol() {
        return Protocol.GLM;
    }

    @Override
    public String path() {
        return "/chat/completions";
    }

    @Override
    public String modelsPath() {
        return "/models";
    }

    /** BigModel v4 默认在流式尾帧返回用量，不额外注入 stream_options 以避免部分版本报参数错误。 */
    @Override
    public void prepare(ObjectNode body, boolean stream) {
        // BigModel v4 无需注入 stream_options
    }

    @Override
    public ObjectNode probeBody(String upstreamModel) {
        ObjectNode body = JsonNodeFactory.instance.objectNode()
                .put("model", upstreamModel)
                .put("max_tokens", 16);
        body.putArray("messages").addObject().put("role", "user").put("content", "ping");
        return body;
    }

    @Override
    public void readUsage(JsonNode node, Usage usage) {
        JsonNode u = node.path("usage");
        if (!u.isObject()) return;
        JsonNode details = u.path("prompt_tokens_details");
        long cacheRead = details.path("cached_tokens").isNumber()
                ? details.get("cached_tokens").asLong(0)
                : u.path("cached_tokens").asLong(0);
        long cacheWrite = details.path("cache_write_tokens").asLong(0);
        usage.cacheRead = Math.max(0, cacheRead);
        usage.cacheWrite = Math.max(0, cacheWrite);
        usage.input = Math.max(0, u.path("prompt_tokens").asLong(0) - usage.cacheRead - usage.cacheWrite);
        usage.output = u.path("completion_tokens").asLong(0);
    }

    @Override
    public List<String> parseModelIds(JsonNode body) {
        List<String> ids = new ArrayList<>();
        for (JsonNode m : body.path("data")) {
            String id = m.path("id").asString("");
            if (id.isEmpty()) id = m.path("model_code").asString("");
            if (!id.isEmpty()) ids.add(id);
        }
        if (ids.isEmpty()) {
            for (JsonNode m : body.path("models")) {
                String id = m.path("id").asString("");
                if (id.isEmpty()) id = m.path("name").asString("");
                if (!id.isEmpty()) ids.add(id);
            }
        }
        return ids;
    }

    @Override
    public String formatUpstreamModelsError(int status, String responseSnippet) {
        if (status == 404 || status == 405) {
            return "智谱 BigModel v4 接口暂不支持拉取 /models 模型列表（HTTP " + status
                    + "），请点击「添加一行」手动填写对外模型与上游模型名，再通过「测试」按钮验证连通性";
        }
        String extracted = extractErrorMessage(responseSnippet == null ? null : responseSnippet.getBytes(StandardCharsets.UTF_8));
        return "智谱上游返回 HTTP " + status + ": " + extracted;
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
                String code = err.path("code").asString("");
                String msg = err.path("message").asString("");
                if (!code.isEmpty() && !msg.isEmpty()) return "[" + code + "] " + msg;
                if (!msg.isEmpty()) return msg;
            }
            String code = root.path("code").asString("");
            String msg = root.path("msg").asString("");
            if (msg.isEmpty()) msg = root.path("message").asString("");
            if (!code.isEmpty() && !msg.isEmpty()) return "[" + code + "] " + msg;
            if (!msg.isEmpty()) return msg;
        } catch (JacksonException ignored) {
            // 非 JSON 错误体按原文返回
        }
        return raw;
    }

    /** 智谱要求保留历史思考时原样传回。 */
    @Override
    protected boolean echoesReasoning(CanonicalRequest request) {
        return request.messages().stream().flatMap(m -> m.parts().stream())
                .anyMatch(ContentPart.ReasoningPart.class::isInstance);
    }

    /** {@code tool_choice} 只支持 auto，结构化输出只支持 json_object（docs.bigmodel.cn 对话补全）。 */
    @Override
    protected void applyOptions(ObjectNode body, CanonicalRequest request) {
        JsonNode toolChoice = body.remove("tool_choice");
        if (toolChoice != null && "none".equals(toolChoice.asString(""))) body.remove("tools");
        applyJsonObjectOnly(body, request);
        String effort = request.options().reasoningEffort();
        if ("none".equals(effort)) {
            body.putObject("thinking").put("type", "disabled");
        } else if (effort != null && EFFORT_MODELS.matcher(request.model()).find()) {
            body.put("reasoning_effort", switch (effort) {
                case "minimal", "low" -> "low";
                case "xhigh", "max" -> "max";
                default -> "high";
            });
        }
    }

    @Override
    protected void encodeFile(ObjectNode target, ContentPart.FilePart file) {
        if (file.filename() != null) target.put("filename", file.filename());
        if (file.url() != null) target.put("file_url", file.url());
        else target.put("file_data", file.dataUri());
    }
}
