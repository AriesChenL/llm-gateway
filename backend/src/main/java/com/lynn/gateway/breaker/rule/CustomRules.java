package com.lynn.gateway.breaker.rule;

import com.lynn.gateway.breaker.BreakerRule;
import com.lynn.gateway.breaker.BreakerSettings;
import com.lynn.gateway.breaker.BreakerSettingsSource;
import com.lynn.gateway.breaker.CallHistory;
import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.Trip;
import java.util.Comparator;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** 后台添加的「状态码 / 错误关键词 → 熔断多久」规则；多条命中时取熔断最久的那条。 */
@Component
public class CustomRules implements BreakerRule {
    private final BreakerSettingsSource settings;

    public CustomRules(BreakerSettingsSource settings) {
        this.settings = settings;
    }

    @Override
    public String name() {
        return "custom";
    }

    @Override
    public Optional<Trip> evaluate(CallOutcome outcome, CallHistory history) {
        return settings.current().customRules().stream()
                .filter(rule -> rule.matches(outcome))
                .max(Comparator.comparing(BreakerSettings.CustomRule::openDuration))
                .map(rule -> new Trip(rule.openDuration(), "命中自定义规则「" + rule.name() + "」（" + describe(outcome) + "）"));
    }

    private static String describe(CallOutcome o) {
        return o.failure() != CallOutcome.Failure.NONE ? o.failure().name() : "HTTP " + o.status();
    }
}
