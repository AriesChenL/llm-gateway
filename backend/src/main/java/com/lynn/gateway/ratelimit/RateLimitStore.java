package com.lynn.gateway.ratelimit;

import java.time.Duration;
import java.util.Optional;

/** API Key 限流后端抽象：支持 RPM（每分钟请求数）与 TPM（每分钟 Token 数）；单机走内存，启用 Redis 时走 Lua 原子分布式计数。 */
public interface RateLimitStore {

    /**
     * 申请一个请求名额（RPM）。
     *
     * @param keyId    API Key ID
     * @param rpmLimit 每分钟上限；{@code null} 表示不限流
     * @return 允许时返回 empty；超限时返回距离下个窗口的等待时长
     */
    Optional<Duration> tryAcquire(long keyId, Integer rpmLimit);

    /**
     * 检查该 API Key 当前 60 秒窗口的 Token 用量是否已触及 TPM 上限。
     *
     * @param keyId    API Key ID
     * @param tpmLimit 每分钟 Token 上限；{@code null} 表示不限
     * @return 未超限时返回 empty；已超限时返回距离下个窗口的等待时长
     */
    default Optional<Duration> checkTpm(long keyId, Integer tpmLimit) {
        return Optional.empty();
    }

    /**
     * 请求结算后将实际消耗的 Token 数记入当前 60 秒 TPM 窗口。
     */
    default void recordTokens(long keyId, Integer tpmLimit, long tokens) {}
}
