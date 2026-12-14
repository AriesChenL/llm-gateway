package com.lynn.gateway.ratelimit;

import com.lynn.gateway.domain.ApiKey;
import java.time.Duration;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 按 API Key 限制每分钟请求数（固定窗口：每分钟一个周期）。
 *
 * <p>单机模式由 {@link LocalRateLimitStore}（Resilience4j）驱动；
 * 配置了 Redis 时自动切换至 {@link RedisRateLimitStore}，实现多实例共享配额。
 */
@Component
public class KeyRateLimiter {
    private final RateLimitStore store;

    /** 供单测直接构造单机限流器使用。 */
    public KeyRateLimiter() {
        this(new LocalRateLimitStore());
    }

    @Autowired
    public KeyRateLimiter(RateLimitStore store) {
        this.store = store;
    }

    /** @return 允许时返回 empty；超限时返回还要等多久 */
    public Optional<Duration> tryAcquire(ApiKey key) {
        return store.tryAcquire(key.id(), key.rpmLimit());
    }

    /** 检查该 Key 当前分钟窗口是否已触发 TPM 上限。 */
    public Optional<Duration> checkTpm(ApiKey key) {
        return store.checkTpm(key.id(), key.tpmLimit());
    }

    /** 请求结算后累加实际消耗 Token 到当前分钟窗口。 */
    public void recordTokens(ApiKey key, long totalTokens) {
        store.recordTokens(key.id(), key.tpmLimit(), totalTokens);
    }
}
