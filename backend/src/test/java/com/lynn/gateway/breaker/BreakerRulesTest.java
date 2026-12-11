package com.lynn.gateway.breaker;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.breaker.rule.CustomRules;
import com.lynn.gateway.breaker.rule.QuotaExhaustedRule;
import com.lynn.gateway.breaker.rule.RetryAfterRule;
import com.lynn.gateway.breaker.rule.UpstreamAuthRule;
import java.time.Duration;
import java.util.List;
import java.util.Set;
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
        UpstreamAuthRule rule = new UpstreamAuthRule(props::defaults);
        assertThat(rule.evaluate(response(401, "{}", null), noHistory)).get()
                .extracting(Trip::openFor).isEqualTo(Duration.ofMinutes(10));
        assertThat(rule.evaluate(response(403, "{}", null), noHistory)).isPresent();
        assertThat(rule.evaluate(response(400, "{}", null), noHistory)).isEmpty();
        assertThat(rule.evaluate(response(500, "{}", null), noHistory)).isEmpty();
    }

    @Test
    void quotaRuleRecognizesEachProvidersMessage() {
        QuotaExhaustedRule rule = new QuotaExhaustedRule(props::defaults);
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
        RetryAfterRule rule = new RetryAfterRule(props::defaults);
        assertThat(rule.evaluate(response(429, "{}", Duration.ofSeconds(20)), noHistory)).get()
                .extracting(Trip::openFor).isEqualTo(Duration.ofSeconds(20));
        assertThat(rule.evaluate(response(503, "{}", Duration.ofHours(5)), noHistory)).get()
                .extracting(Trip::openFor).isEqualTo(Duration.ofMinutes(10));
        // 没给 Retry-After 时交给错误率规则处理
        assertThat(rule.evaluate(response(429, "{}", null), noHistory)).isEmpty();
    }

    private BreakerSettings with(List<BreakerSettings.CustomRule> custom, boolean authOn) {
        BreakerSettings d = props.defaults();
        return new BreakerSettings(d.errorRate(), new BreakerSettings.Toggle(authOn, Duration.ofMinutes(10)),
                d.quotaExhausted(), d.retryAfter(), custom);
    }

    private static BreakerSettings.CustomRule rule(String name, Set<Integer> codes, String keyword, Duration openFor,
                                                   boolean enabled) {
        return new BreakerSettings.CustomRule(1, name, codes, keyword, openFor, enabled);
    }

    @Test
    void builtInRuleCanBeSwitchedOff() {
        UpstreamAuthRule rule = new UpstreamAuthRule(() -> with(List.of(), false));
        assertThat(rule.evaluate(response(401, "{}", null), noHistory)).isEmpty();
    }

    @Test
    void customRuleMatchesStatusCodeKeywordOrBoth() {
        CallOutcome overloaded529 = response(529, "{\"error\":\"Overloaded\"}", null);
        CallOutcome overloaded400 = response(400, "{\"error\":\"Engine is OVERLOADED\"}", null);
        CallOutcome plain529 = response(529, "{}", null);

        assertThat(new CustomRules(() -> with(List.of(rule("529", Set.of(529), null, Duration.ofMinutes(1), true)), true))
                .evaluate(plain529, noHistory)).get().extracting(Trip::reason).asString().contains("529");

        CustomRules byKeyword = new CustomRules(() -> with(List.of(rule("过载", Set.of(), "overloaded", Duration.ofMinutes(5), true)), true));
        assertThat(byKeyword.evaluate(overloaded400, noHistory)).get().extracting(Trip::openFor).isEqualTo(Duration.ofMinutes(5));
        assertThat(byKeyword.evaluate(plain529, noHistory)).isEmpty();

        // 两个都填时要同时满足
        CustomRules both = new CustomRules(() -> with(List.of(rule("529 过载", Set.of(529), "overloaded", Duration.ofMinutes(5), true)), true));
        assertThat(both.evaluate(overloaded529, noHistory)).isPresent();
        assertThat(both.evaluate(overloaded400, noHistory)).isEmpty();
        assertThat(both.evaluate(plain529, noHistory)).isEmpty();
    }

    @Test
    void customRuleIgnoresSuccessesAndDisabledRulesAndLongestWins() {
        CustomRules rules = new CustomRules(() -> with(List.of(
                rule("短", Set.of(503), null, Duration.ofSeconds(30), true),
                rule("长", Set.of(503), null, Duration.ofMinutes(10), true),
                rule("停用", Set.of(503), null, Duration.ofHours(1), false)), true));
        assertThat(rules.evaluate(response(503, "{}", null), noHistory)).get()
                .extracting(Trip::openFor).isEqualTo(Duration.ofMinutes(10));

        CustomRules any = new CustomRules(() -> with(List.of(rule("ok", Set.of(), "ok", Duration.ofMinutes(1), true)), true));
        assertThat(any.evaluate(CallOutcome.response(1, 200, "ok", null, Duration.ZERO), noHistory)).isEmpty();
    }
}
