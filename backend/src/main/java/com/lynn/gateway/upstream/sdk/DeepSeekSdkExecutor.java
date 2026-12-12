package com.lynn.gateway.upstream.sdk;

import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ir.CanonicalUsage;
import com.lynn.gateway.upstream.UpstreamProperties;
import com.lynn.gateway.upstream.UpstreamUrls;
import com.openai.core.JsonValue;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.completions.CompletionUsage;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * DeepSeek 官方推荐 SDK 接入执行器（DeepSeek 无独立官方 Java SDK，官方推荐使用 OpenAI SDK 指向
 * {@code https://api.deepseek.com}），专项提取：
 * <ul>
 *   <li>{@code usage.prompt_cache_hit_tokens} → 网关缓存读 token</li>
 *   <li>{@code usage.prompt_cache_miss_tokens} → 未命中缓存的输入 token</li>
 *   <li>{@code reasoning_content}（流式与非流式，由基类从 SDK 扩展属性读取并透传）</li>
 * </ul>
 */
@Component
public class DeepSeekSdkExecutor extends AbstractOpenAiSdkExecutor {

    public DeepSeekSdkExecutor(UpstreamProperties properties) {
        super(properties);
    }

    @Override
    public Protocol protocol() {
        return Protocol.DEEPSEEK;
    }

    /** DeepSeek 官方 API 直接挂载在根路径 /chat/completions 与 /models（若用户填了 /v1 也同样兼容）。 */
    @Override
    protected String resolveSdkBaseUrl(String baseUrl) {
        return UpstreamUrls.stripTrailingSlashes(baseUrl);
    }

    /** DeepSeek 官方 /chat/completions 仍要求 wire 字段 {@code max_tokens}，而非 OpenAI 的 {@code max_completion_tokens}。 */
    @Override
    @SuppressWarnings("deprecation")
    protected void applyMaxTokens(ChatCompletionCreateParams.Builder b, long maxTokens) {
        b.maxTokens(maxTokens);
    }

    @Override
    protected CanonicalUsage decodeUsage(CompletionUsage usage) {
        Map<String, JsonValue> props = usage._allProperties();
        long prompt = usage.promptTokens().orElse(0L);
        long completion = usage.completionTokens().orElse(0L);
        long cacheRead = hasNumberProperty(props, "prompt_cache_hit_tokens")
                ? readLongProperty(props, "prompt_cache_hit_tokens")
                : usage.promptTokensDetails().flatMap(CompletionUsage.PromptTokensDetails::cachedTokens).orElse(0L);
        long cacheWrite = readLongProperty(
                usage.promptTokensDetails().map(CompletionUsage.PromptTokensDetails::_allProperties).orElse(Map.of()),
                "cache_write_tokens");
        long input = hasNumberProperty(props, "prompt_cache_miss_tokens")
                ? Math.max(0L, readLongProperty(props, "prompt_cache_miss_tokens") - cacheWrite)
                : Math.max(0L, prompt - cacheRead - cacheWrite);
        long reasoning = usage.completionTokensDetails()
                .flatMap(CompletionUsage.CompletionTokensDetails::reasoningTokens)
                .orElse(0L);
        return new CanonicalUsage(input, completion, Math.max(0L, cacheRead), Math.max(0L, cacheWrite), Math.max(0L, reasoning));
    }
}
