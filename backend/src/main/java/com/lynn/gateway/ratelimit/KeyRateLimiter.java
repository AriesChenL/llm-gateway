package com.lynn.gateway.ratelimit;

import com.lynn.gateway.domain.ApiKey;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.internal.AtomicRateLimiter;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 按 API Key 限制每分钟请求数（Resilience4j RateLimiter，固定窗口：每分钟一个周期）。
 *
 * <p>后台改了上限就换一个新的限流器，新上限立即生效；Resilience4j 自带的 changeLimitForPeriod
 * 要到下一个周期才生效，调高上限后用户还会被卡最多一分钟。
 * 计数只存在本实例内存里，多实例部署时每个实例各算各的。
 */
@Component
public class KeyRateLimiter {
    private static final Duration PERIOD = Duration.ofMinutes(1);

    private record Entry(int rpm, RateLimiter limiter) {}

    private final Map<Long, Entry> limiters = new ConcurrentHashMap<>();

    /** @return 允许时返回 empty；超限时返回还要等多久 */
    public Optional<Duration> tryAcquire(ApiKey key) {
        if (key.rpmLimit() == null) {
            limiters.remove(key.id());
            return Optional.empty();
        }
        int rpm = key.rpmLimit();
        RateLimiter limiter = limiters.compute(key.id(),
                (id, current) -> current != null && current.rpm() == rpm ? current : new Entry(rpm, create(id, rpm)))
                .limiter();
        if (limiter.acquirePermission()) return Optional.empty();
        return Optional.of(waitTime(limiter));
    }

    private static RateLimiter create(long keyId, int rpm) {
        return RateLimiter.of("api-key-" + keyId, RateLimiterConfig.custom()
                .limitForPeriod(rpm)
                .limitRefreshPeriod(PERIOD)
                // 拿不到名额立即拒绝，不排队等
                .timeoutDuration(Duration.ZERO)
                .build());
    }

    private static Duration waitTime(RateLimiter limiter) {
        if (limiter instanceof AtomicRateLimiter atomic) {
            return Duration.ofNanos(atomic.getDetailedMetrics().getNanosToWait());
        }
        return PERIOD;
    }
}
