package com.lynn.gateway.breaker.rule;

import com.lynn.gateway.breaker.BreakerSettings;
import com.lynn.gateway.breaker.BreakerSettingsSource;
import com.lynn.gateway.breaker.BreakerRule;
import com.lynn.gateway.breaker.CallHistory;
import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.Trip;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** 上游返回 401/403：渠道 Key 失效或没有权限，短时间内重试也没用，直接熔断较长时间。 */
@Component
public class UpstreamAuthRule implements BreakerRule {
    private final BreakerSettingsSource settings;

    public UpstreamAuthRule(BreakerSettingsSource settings) {
        this.settings = settings;
    }

    @Override
    public String name() {
        return "upstream-auth";
    }

    @Override
    public Optional<Trip> evaluate(CallOutcome outcome, CallHistory history) {
        BreakerSettings.Toggle config = settings.current().authFailure();
        if (!config.enabled()) return Optional.empty();
        if (outcome.status() != 401 && outcome.status() != 403) return Optional.empty();
        return Optional.of(new Trip(config.openDuration(), "上游鉴权失败（HTTP " + outcome.status() + "），请检查渠道 Key"));
    }
}
