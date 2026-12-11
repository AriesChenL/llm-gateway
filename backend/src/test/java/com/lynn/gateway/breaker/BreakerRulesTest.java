package com.lynn.gateway.breaker;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.breaker.rule.QuotaExhaustedRule;
import com.lynn.gateway.breaker.rule.RetryAfterRule;
import com.lynn.gateway.breaker.rule.UpstreamAuthRule;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class BreakerRulesTest {
    private final BreakerProperties props = new BreakerProperties(20, 10, 50, Duration.ofSeconds(60), 1, 50,
            new BreakerProperties.AuthFailure(Duration.ofMinutes(10)),
            new BreakerProperties.QuotaExhausted(Duration.ofHours(1)),
            new BreakerProperties.RetryAfterRule(Duration.ofMinutes(10)));
    private final CallHistory noHistory = List::of;

    private static CallOutcome response(int status, String body, Duration retryAfter) {
        return CallOutcome.response(1, status, body, retryAfter, Duration.ofMillis(10));
    }

    @Test
    void authRuleTripsOn401And403Only() {
        UpstreamAuthRule rule = new UpstreamAuthRule(props);
        assertThat(rule.evaluate(response(401, "{}", null), noHistory)).get()
                .extracting(Trip::openFor).isEqualTo(Duration.ofMinutes(10));
        assertThat(rule.evaluate(response(403, "{}", null), noHistory)).isPresent();
        assertThat(rule.evaluate(response(400, "{}", null), noHistory)).isEmpty();
        assertThat(rule.evaluate(response(500, "{}", null), noHistory)).isEmpty();
    }

    @Test
    void quotaRuleRecognizesEachProvidersMessage() {
        QuotaExhaustedRule rule = new QuotaExhaustedRule(props);
        // OpenAI：429 + insufficient_quota
        assertThat(rule.evaluate(response(429, "{\"error\":{\"code\":\"insufficient_quota\"}}", null), noHistory))
                .get().extracting(Trip::openFor).isEqualTo(Duration.ofHours(1));
        // Anthropic：400 + credit balance is too low
        assertThat(rule.evaluate(response(400,
                "{\"type\":\"error\",\"error\":{\"message\":\"Your credit balance is too low to access the API\"}}", null),
                noHistory)).isPresent();
        // 普通的 400 不算
        assertThat(rule.evaluate(response(400, "{\"error\":\"max_tokens too large\"}", null), noHistory)).isEmpty();
    }

    @Test
    void retryAfterRuleFollowsUpstreamButCapsIt() {
        RetryAfterRule rule = new RetryAfterRule(props);
        assertThat(rule.evaluate(response(429, "{}", Duration.ofSeconds(20)), noHistory)).get()
                .extracting(Trip::openFor).isEqualTo(Duration.ofSeconds(20));
        assertThat(rule.evaluate(response(503, "{}", Duration.ofHours(5)), noHistory)).get()
                .extracting(Trip::openFor).isEqualTo(Duration.ofMinutes(10));
        // 没给 Retry-After 时交给错误率规则处理
        assertThat(rule.evaluate(response(429, "{}", null), noHistory)).isEmpty();
    }
}
