package com.lynn.gateway.ratelimit;

import java.time.Duration;
import java.util.Optional;

/** API Key 限流后端抽象：单机走 Resilience4j 内存，启用 Redis 时走 Lua 原子分布式计数。 */
public interface RateLimitStore {

    /**
     * 申请一个请求名额。
     *
     * @param keyId    API Key ID
     * @param rpmLimit 每分钟上限；{@code null} 表示不限流
     * @return 允许时返回 empty；超限时返回距离下个窗口的等待时长
     */
    Optional<Duration> tryAcquire(long keyId, Integer rpmLimit);
}
