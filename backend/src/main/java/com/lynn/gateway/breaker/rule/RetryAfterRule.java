package com.lynn.gateway.breaker.rule;

import com.lynn.gateway.breaker.BreakerProperties;
import com.lynn.gateway.breaker.BreakerRule;
import com.lynn.gateway.breaker.CallHistory;
import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.Trip;
import java.time.Duration;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** 上游在 429/503 上明确给了 Retry-After：照它说的时间冷却，期间不再往这个渠道发请求。 */
@Component
public class RetryAfterRule implements BreakerRule {
    private final BreakerProperties.RetryAfterRule config;

    public RetryAfterRule(BreakerProperties properties) {
        this.config = properties.retryAfter();
    }

    @Override
    public String name() {
        return "retry-after";
    }

    @Override
    public Optional<Trip> evaluate(CallOutcome outcome, CallHistory history) {
        if (outcome.status() != 429 && outcome.status() != 503) return Optional.empty();
        Duration wait = outcome.retryAfter();
        if (wait == null || wait.isZero()) return Optional.empty();
        Duration openFor = wait.compareTo(config.maxOpenDuration()) > 0 ? config.maxOpenDuration() : wait;
        return Optional.of(new Trip(openFor, "上游限流（HTTP " + outcome.status() + "），要求 " + wait.toSeconds() + " 秒后重试"));
    }
}
