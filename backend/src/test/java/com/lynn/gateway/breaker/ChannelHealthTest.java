package com.lynn.gateway.breaker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ChannelHealthTest {
    private static final Duration OPEN = Duration.ofMillis(300);

    private static BreakerProperties props() {
        return new BreakerProperties(4, 4, 50, OPEN, 1, 10,
                new BreakerProperties.AuthFailure(Duration.ofMinutes(10)),
                new BreakerProperties.QuotaExhausted(Duration.ofHours(1)),
                new BreakerProperties.RetryAfterRule(Duration.ofMinutes(10)));
    }

    private static CallOutcome ok(long channel) {
        return CallOutcome.response(channel, 200, null, null, Duration.ofMillis(5));
    }

    private static CallOutcome status(long channel, int status) {
        return CallOutcome.response(channel, status, "{}", null, Duration.ofMillis(5));
    }

    private static CallOutcome timeout(long channel) {
        return CallOutcome.failed(channel, CallOutcome.Failure.TIMEOUT, "timeout", Duration.ofSeconds(1));
    }

    /** 测试用的自定义规则：上游返回 418 时熔断 200ms。演示扩展点：只要注册一个规则就能生效。 */
    private static BreakerRule teapotRule(Duration openFor) {
        return new BreakerRule() {
            public String name() { return "teapot"; }

            public Optional<Trip> evaluate(CallOutcome o, CallHistory h) {
                return o.status() == 418 ? Optional.of(new Trip(openFor, "teapot")) : Optional.empty();
            }
        };
    }

    /** 测试用的有状态规则：最近连续 3 次超时就熔断，演示规则如何使用 CallHistory。 */
    private static final BreakerRule THREE_TIMEOUTS = new BreakerRule() {
        public String name() { return "three-timeouts"; }

        public Optional<Trip> evaluate(CallOutcome o, CallHistory h) {
            List<CallOutcome> recent = h.recent();
            if (recent.size() < 3) return Optional.empty();
            boolean allTimeouts = recent.subList(recent.size() - 3, recent.size()).stream()
                    .allMatch(c -> c.failure() == CallOutcome.Failure.TIMEOUT);
            return allTimeouts ? Optional.of(new Trip(Duration.ofMinutes(5), "连续 3 次超时")) : Optional.empty();
        }
    };

    @Test
    void errorRateAboveThresholdOpensTheChannel() {
        ChannelHealth health = new ChannelHealth(props(), props()::defaults, List.of());
        health.record(ok(1));
        health.record(ok(1));
        health.record(status(1, 500));
        assertThat(health.tryAcquire(1)).isTrue();
        health.record(status(1, 502));

        // 4 次里错了 2 次，正好 50%
        assertThat(health.tryAcquire(1)).isFalse();
        assertThat(health.status(1).state()).isEqualTo("OPEN");
        assertThat(health.status(1).reason()).contains("错误率 50%");
    }

    @Test
    void clientErrorsDoNotCountAgainstTheChannel() {
        ChannelHealth health = new ChannelHealth(props(), props()::defaults, List.of());
        for (int i = 0; i < 4; i++) health.record(status(1, 400));
        assertThat(health.status(1).state()).isEqualTo("CLOSED");
    }

    @Test
    void customRuleOpensForItsOwnDurationThenHalfOpenProbeCloses() throws Exception {
        ChannelHealth health = new ChannelHealth(props(), props()::defaults, List.of(teapotRule(Duration.ofMillis(200))));
        assertThat(health.record(status(1, 418))).isPresent();
        assertThat(health.tryAcquire(1)).isFalse();
        assertThat(health.status(1).reason()).isEqualTo("teapot");

        Thread.sleep(250);
        // 到期后放一个试探请求，名额只有一个
        assertThat(health.tryAcquire(1)).isTrue();
        assertThat(health.tryAcquire(1)).isFalse();
        health.record(ok(1));
        assertThat(health.status(1).state()).isEqualTo("CLOSED");
        assertThat(health.status(1).reason()).isNull();
    }

    @Test
    void failedProbeOpensAgain() throws Exception {
        ChannelHealth health = new ChannelHealth(props(), props()::defaults, List.of(teapotRule(Duration.ofMillis(100))));
        health.record(status(1, 418));
        Thread.sleep(150);
        assertThat(health.tryAcquire(1)).isTrue();
        health.record(status(1, 503));
        assertThat(health.status(1).state()).isEqualTo("OPEN");
        assertThat(health.status(1).reason()).contains("试探仍失败");
    }

    @Test
    void releasedPermitCanBeUsedByTheNextRequest() throws Exception {
        ChannelHealth health = new ChannelHealth(props(), props()::defaults, List.of(teapotRule(Duration.ofMillis(100))));
        health.record(status(1, 418));
        Thread.sleep(150);
        assertThat(health.tryAcquire(1)).isTrue();
        // 调用方断开，这次不算
        health.release(1);
        assertThat(health.tryAcquire(1)).isTrue();
    }

    @Test
    void longestTripWinsWhenSeveralRulesMatch() {
        ChannelHealth health = new ChannelHealth(props(), props()::defaults,
                List.of(teapotRule(Duration.ofSeconds(1)), teapotRule(Duration.ofMinutes(3))));
        assertThat(health.record(status(1, 418))).get().extracting(Trip::openFor).isEqualTo(Duration.ofMinutes(3));
    }

    @Test
    void rulesCanLookAtRecentHistory() {
        ChannelHealth health = new ChannelHealth(props(), props()::defaults, List.of(THREE_TIMEOUTS));
        health.record(timeout(1));
        health.record(timeout(1));
        assertThat(health.status(1).state()).isEqualTo("CLOSED");
        assertThat(health.record(timeout(1))).get().extracting(Trip::reason).isEqualTo("连续 3 次超时");
        // 历史按渠道隔离
        health.record(timeout(2));
        assertThat(health.status(2).state()).isEqualTo("CLOSED");
    }

    @Test
    void resetClosesAndForgetsHistory() {
        ChannelHealth health = new ChannelHealth(props(), props()::defaults, List.of(THREE_TIMEOUTS));
        for (int i = 0; i < 3; i++) health.record(timeout(1));
        health.reset(1);
        assertThat(health.tryAcquire(1)).isTrue();
        // 历史也清空了，再来一次超时不会立刻凑够 3 次
        assertThat(health.record(timeout(1))).isEmpty();
    }

    /** 生产上是后台保存后 StoredBreakerSettings 换了快照，熔断器下一次调用时读到新配置。 */
    @Test
    void errorRateConfigChangedAtRuntimeAppliesAndKeepsOpenChannelsOpen() {
        AtomicReference<BreakerSettings> current = new AtomicReference<>(props().defaults());
        ChannelHealth health = new ChannelHealth(props(), current::get, List.of(teapotRule(Duration.ofSeconds(10))));
        health.record(status(1, 418));
        assertThat(health.tryAcquire(1)).isFalse();

        // 后台把窗口改成 2 次、至少 2 次就判断
        BreakerSettings s = current.get();
        current.set(new BreakerSettings(new BreakerSettings.ErrorRate(2, 2, 50, OPEN, 1),
                s.authFailure(), s.quotaExhausted(), s.retryAfter(), s.customRules()));

        // 按原定时间继续熔断
        assertThat(health.tryAcquire(1)).isFalse();
        assertThat(health.status(1).reason()).isEqualTo("teapot");
        // 新配置下 2 次里错 1 次就到 50%；旧配置要 4 次才开始判断
        health.record(status(2, 500));
        health.record(ok(2));
        assertThat(health.status(2).state()).isEqualTo("OPEN");
        assertThat(health.status(2).reason()).contains("最近 2 次");
    }
}
