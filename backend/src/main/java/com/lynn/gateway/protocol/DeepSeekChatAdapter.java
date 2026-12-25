package com.lynn.gateway.protocol;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalToolChoice;
import com.lynn.gateway.protocol.ir.ContentPart;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * DeepSeek 官方原生 Chat Completions 协议适配器（默认 Base URL {@code https://api.deepseek.com}）。
 *
 * <p>复用 OpenAI 线格式编解码基类，同时专项适配：
 * <ul>
 *   <li>标准路径 {@code POST /chat/completions} 与 {@code GET /models}</li>
 *   <li>原生缓存字段 {@code usage.prompt_cache_hit_tokens} / {@code usage.prompt_cache_miss_tokens}</li>
 *   <li>{@code deepseek-reasoner} / {@code deepseek-r1} 的 {@code reasoning_content}（流式与非流式）</li>
 * </ul>
 */
@Component
public class DeepSeekChatAdapter extends AbstractOpenAiChatAdapter {

    @Override
    public Protocol protocol() {
        return Protocol.DEEPSEEK;
    }

    @Override
    public String path() {
        return "/chat/completions";
    }

    @Override
    public String modelsPath() {
        return "/models";
    }

    /** DeepSeek 流式接口同样通过 stream_options.include_usage 返回最终用量（含缓存命中统计）。 */
    @Override
    public void prepare(ObjectNode body, boolean stream) {
        enableStreamUsage(body, stream);
    }

    /**
     * 优先解析 DeepSeek 原生缓存字段 {@code prompt_cache_hit_tokens} / {@code prompt_cache_miss_tokens}，
     * 避免因缺少 {@code prompt_tokens_details.cached_tokens} 导致缓存命中率为 0；同时兼容标准细节字段。
     */
    @Override
    public void readUsage(JsonNode node, Usage usage) {
        JsonNode u = node.path("usage");
        if (!u.isObject()) return;
        JsonNode details = u.path("prompt_tokens_details");
        long cacheRead = u.path("prompt_cache_hit_tokens").isNumber()
                ? u.get("prompt_cache_hit_tokens").asLong(0)
                : details.path("cached_tokens").asLong(0);
        long cacheWrite = details.path("cache_write_tokens").asLong(0);
        long input = u.path("prompt_cache_miss_tokens").isNumber()
                ? Math.max(0, u.get("prompt_cache_miss_tokens").asLong(0) - cacheWrite)
                : Math.max(0, u.path("prompt_tokens").asLong(0) - cacheRead - cacheWrite);

        usage.cacheRead = Math.max(0, cacheRead);
        usage.cacheWrite = Math.max(0, cacheWrite);
        usage.input = input;
        usage.output = u.path("completion_tokens").asLong(0);
    }

    /**
     * 思考模式下带工具的请求必须回传此前每一轮的 {@code reasoning_content}，缺一轮就 400
     * （https://api-docs.deepseek.com/guides/thinking_mode）；凑不齐时改为关闭思考。
     */
    @Override
    protected boolean echoesReasoning(CanonicalRequest request) {
        return !request.tools().isEmpty() && !thinkingDisabled(request);
    }

    private static boolean thinkingDisabled(CanonicalRequest request) {
        if ("none".equals(request.options().reasoningEffort())) return true;
        // 思考模式下 tool_choice 只能是 auto 或 none
        CanonicalToolChoice choice = request.toolChoice();
        if (choice != null && (choice.mode() == CanonicalToolChoice.Mode.REQUIRED
                || choice.mode() == CanonicalToolChoice.Mode.SPECIFIC)) {
            return true;
        }
        return !request.tools().isEmpty() && request.messages().stream()
                .filter(m -> m.role() == CanonicalMessage.Role.ASSISTANT)
                .anyMatch(m -> m.parts().stream().noneMatch(ContentPart.ReasoningPart.class::isInstance));
    }

    @Override
    protected void applyOptions(ObjectNode body, CanonicalRequest request) {
        applyJsonObjectOnly(body, request);
        if (thinkingDisabled(request)) {
            body.putObject("thinking").put("type", "disabled");
        } else if (request.options().reasoningEffort() != null) {
            body.put("reasoning_effort", switch (request.options().reasoningEffort()) {
                case "minimal", "low" -> "low";
                case "max" -> "max";
                default -> "high";
            });
        }
    }

    @Override
    protected void encodeFile(ObjectNode target, ContentPart.FilePart file) {
        throw MediaParts.unsupported("files");
    }
}
