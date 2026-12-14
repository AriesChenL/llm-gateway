package com.lynn.gateway.breaker;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.alert.AlertEvent;
import com.lynn.gateway.alert.AlertEventType;
import com.lynn.gateway.alert.AlertPublisher;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.routing.AffinityChannelSelector;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ChannelLatencyTrackerTest {

    @Test
    void slowP90TtftDemotesChannelInAffinityRoutingAndRecoversAfterCooldown() {
        BreakerSettings settings = new BreakerSettings(
                new BreakerSettings.ErrorRate(20, 10, 50f, Duration.ofSeconds(60), 1),
                new BreakerSettings.Toggle(true, Duration.ofMinutes(10)),
                new BreakerSettings.Toggle(true, Duration.ofHours(1)),
                new BreakerSettings.Toggle(true, Duration.ofMinutes(10)),
                List.of(),
                new BreakerSettings.SlowRouting(true, 3000, 5, 3, Duration.ofSeconds(60)));

        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-14T00:00:00Z"));
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };

        List<AlertEvent> fired = new ArrayList<>();
        AlertPublisher publisher = new AlertPublisher() {
            @Override public void publish(AlertEvent event) { fired.add(event); }
            @Override public void checkUserLowBalance(long userId, String userName, BigDecimal currentBalance) {}
        };

        ChannelLatencyTracker tracker = new ChannelLatencyTracker(() -> settings, publisher, clock);
        AffinityChannelSelector selector = new AffinityChannelSelector(tracker);

        Channel highPrioSlow = new Channel(1L, "slow-primary", "openai", "https://a.test", "k", null, Map.of("m", "m"), 100, 1);
        Channel lowPrioFast = new Channel(2L, "fast-backup", "openai", "https://b.test", "k", null, Map.of("m", "m"), 10, 1);

        // 初始正常时高优先级渠道排第一
        assertThat(selector.order(List.of(highPrioSlow, lowPrioFast), "sess-1"))
                .extracting(Channel::id).containsExactly(1L, 2L);

        // 连续 3 次慢首字触发软降级，仅发送一次告警
        tracker.recordTtft(1L, "slow-primary", 4000);
        tracker.recordTtft(1L, "slow-primary", 4500);
        assertThat(tracker.isDegraded(1L)).isFalse();
        tracker.recordTtft(1L, "slow-primary", 5000);
        assertThat(tracker.isDegraded(1L)).isTrue();
        assertThat(tracker.snapshot(1L).p90TtftMs()).isEqualTo(5000);
        assertThat(fired).hasSize(1);
        assertThat(fired.getFirst().type()).isEqualTo(AlertEventType.CHANNEL_DEGRADED);

        // 降权后健康渠道自动排到前面，慢渠道退居兜底位（不直接砍死）
        assertThat(selector.order(List.of(highPrioSlow, lowPrioFast), "sess-1"))
                .extracting(Channel::id).containsExactly(2L, 1L);

        // 再次慢响应延长降权期，但不重复刷告警
        tracker.recordTtft(1L, "slow-primary", 6000);
        assertThat(fired).hasSize(1);

        // 60 秒降权期过后自动恢复优先顺序
        now.set(now.get().plusSeconds(61));
        assertThat(tracker.isDegraded(1L)).isFalse();
        assertThat(selector.order(List.of(highPrioSlow, lowPrioFast), "sess-1"))
                .extracting(Channel::id).containsExactly(1L, 2L);
    }
}
