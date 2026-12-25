package com.lynn.gateway.breaker.rule;

import com.lynn.gateway.breaker.BreakerSettings;
import com.lynn.gateway.breaker.BreakerSettingsSource;
import com.lynn.gateway.breaker.BreakerRule;
import com.lynn.gateway.breaker.CallHistory;
import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.Trip;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 上游账号额度用完。各家的状态码不统一（OpenAI 是 429 + insufficient_quota，Anthropic 是 400 +
 * credit balance is too low），所以按错误信息识别；命中后要等人充值，熔断较长时间。
 */
@Component
public class QuotaExhaustedRule implements BreakerRule {
    private static final Pattern QUOTA_ERROR = Pattern.compile(
            "insufficient_quota|credit balance is too low|exceeded your current quota|billing_hard_limit_reached"
                    + "|exceeded_current_quota_error|insufficient balance|insufficient credits|arrearage|BillOverdue"
                    + "|余额不足|欠费",
            Pattern.CASE_INSENSITIVE);

    private final BreakerSettingsSource settings;

    public QuotaExhaustedRule(BreakerSettingsSource settings) {
        this.settings = settings;
    }

    @Override
    public String name() {
        return "quota-exhausted";
    }

    @Override
    public Optional<Trip> evaluate(CallOutcome outcome, CallHistory history) {
        BreakerSettings.Toggle config = settings.current().quotaExhausted();
        if (!config.enabled()) return Optional.empty();
        if (outcome.status() < 400 || outcome.errorBody() == null) return Optional.empty();
        if (!QUOTA_ERROR.matcher(outcome.errorBody()).find()) return Optional.empty();
        return Optional.of(new Trip(config.openDuration(), "上游账号额度已用完，请给渠道账号充值"));
    }
}
