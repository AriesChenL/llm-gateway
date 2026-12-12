package com.lynn.gateway.protocol;

import com.lynn.gateway.domain.Usage;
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
}
