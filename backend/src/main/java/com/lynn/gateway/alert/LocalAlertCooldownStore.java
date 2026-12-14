package com.lynn.gateway.alert;

import com.lynn.gateway.cluster.RedisEnabledCondition;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * 单机内存告警冷却存储，内置过期清理与容量上限（{@code 10,000} 条）防止长期运行内存泄漏。
 */
@Component
@Conditional(RedisEnabledCondition.Disabled.class)
public class LocalAlertCooldownStore implements AlertCooldownStore {
    private static final int MAX_ENTRIES = 10_000;

    private final Clock clock;
    private final Map<String, Instant> expiresAt = new ConcurrentHashMap<>();

    public LocalAlertCooldownStore() {
        this(Clock.systemUTC());
    }

    private LocalAlertCooldownStore(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    static LocalAlertCooldownStore withClock(Clock clock) {
        return new LocalAlertCooldownStore(clock);
    }

    @Override
    public boolean tryAcquire(String cooldownKey, int cooldownSeconds) {
        if (cooldownSeconds <= 0) return true;
        Instant now = clock.instant();
        if (expiresAt.size() >= MAX_ENTRIES) {
            expiresAt.entrySet().removeIf(e -> !now.isBefore(e.getValue()));
            if (expiresAt.size() >= MAX_ENTRIES) {
                expiresAt.clear();
            }
        }
        AtomicBoolean acquired = new AtomicBoolean(false);
        expiresAt.compute(cooldownKey, (_, existing) -> {
            if (existing != null && now.isBefore(existing)) {
                return existing;
            }
            acquired.set(true);
            return now.plusSeconds(cooldownSeconds);
        });
        return acquired.get();
    }
}
