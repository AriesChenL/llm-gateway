package com.lynn.gateway.protocol.ir;

import com.lynn.gateway.domain.Usage;

/**
 * 内部统一用量模型：与 {@link Usage} 保持一致口径（{@code inputTokens} 不含缓存读写，
 * {@code outputTokens} 为总输出含推理 token），并额外保留 {@code reasoningTokens} 供协议输出细节字段使用。
 */
public record CanonicalUsage(
        long inputTokens,
        long outputTokens,
        long cacheReadTokens,
        long cacheWriteTokens,
        long reasoningTokens) {

    public static final CanonicalUsage EMPTY = new CanonicalUsage(0, 0, 0, 0, 0);

    public long totalPromptTokens() {
        return inputTokens + cacheReadTokens + cacheWriteTokens;
    }

    public long totalTokens() {
        return totalPromptTokens() + outputTokens;
    }

    public void applyTo(Usage target) {
        target.input = inputTokens;
        target.output = outputTokens;
        target.cacheRead = cacheReadTokens;
        target.cacheWrite = cacheWriteTokens;
    }

    public static CanonicalUsage from(Usage u, long reasoningTokens) {
        return new CanonicalUsage(u.input, u.output, u.cacheRead, u.cacheWrite, Math.max(0, reasoningTokens));
    }
}
