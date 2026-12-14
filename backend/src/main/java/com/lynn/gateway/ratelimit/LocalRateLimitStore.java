package com.lynn.gateway.ratelimit;

import com.lynn.gateway.cluster.RedisEnabledCondition;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.internal.AtomicRateLimiter;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * 单机内存限流实现（Resilience4j RateLimiter，每分钟固定窗口）。
 *
 * <p>后台改了上限就换一个新的限流器，新上限立即生效；Resilience4j 自带的 changeLimitForPeriod
 * 要到下一个周期才生效，调高上限后用户还会被卡最多一分钟。
 */
@Component
@Conditional(RedisEnabledCondition.Disabled.class)
public class LocalRateLimitStore implements RateLimitStore {
    private static final Duration PERIOD = Duration.ofMinutes(1);

    private record Entry(int rpm, RateLimiter limiter) {}

    private final Map<Long, Entry> limiters = new ConcurrentHashMap<>();

    @Override
    public Optional<Duration> tryAcquire(long keyId, Integer rpmLimit) {
        if (rpmLimit == null) {
            limiters.remove(keyId);
            return Optional.empty();
        }
        int rpm = rpmLimit;
        RateLimiter limiter = limiters.compute(keyId,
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
