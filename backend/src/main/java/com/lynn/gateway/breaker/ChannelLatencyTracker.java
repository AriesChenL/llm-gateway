package com.lynn.gateway.breaker;

import com.lynn.gateway.alert.AlertEvent;
import com.lynn.gateway.alert.AlertEventType;
import com.lynn.gateway.alert.AlertPublisher;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 渠道实时 TTFT（首字耗时）滑动窗口追踪器，用于软降级感知路由：
 * <ul>
 *   <li>每次成功请求记录 TTFT 毫秒数，通过 {@link ChannelLatencyStore} 计算近 N 次的 P90 TTFT；</li>
 *   <li>单机模式使用本地内存窗口，启用 Redis 时自动切换为 {@link RedisChannelLatencyStore} 多副本共享；</li>
 *   <li>当样本数达到 {@code minimumCalls} 且 P90 TTFT ≥ 阈值时标记为「响应偏慢（降权）」并触发告警；</li>
 *   <li>降权到期或 P90 回落到阈值 80% 以下时自动恢复健康。</li>
 * </ul>
 */
@Component
public class ChannelLatencyTracker {
    private static final Logger log = LoggerFactory.getLogger(ChannelLatencyTracker.class);

    public record Snapshot(boolean degraded, Integer p90TtftMs, Instant degradedUntil, int samples) {
        public static final Snapshot EMPTY = new Snapshot(false, null, null, 0);
    }

    private final BreakerSettingsSource settingsSource;
    private final ChannelLatencyStore store;
    private final AlertPublisher alerts;
    private final Clock clock;

    /** 供单测直接构造（使用可控时钟的本地窗口存储）。 */
    public ChannelLatencyTracker(BreakerSettingsSource settingsSource, AlertPublisher alerts, Clock clock) {
        this(settingsSource, LocalChannelLatencyStore.withClock(clock), alerts, clock);
    }

    /** 供单测/集群测试指定自定义存储后端。 */
    public ChannelLatencyTracker(BreakerSettingsSource settingsSource, ChannelLatencyStore store,
                                 AlertPublisher alerts, Clock clock) {
        this.settingsSource = settingsSource;
        this.store = store;
        this.alerts = alerts == null ? AlertPublisher.NOOP : alerts;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @Autowired
    public ChannelLatencyTracker(BreakerSettingsSource settingsSource, ChannelLatencyStore store,
                                 AlertPublisher alerts) {
        this(settingsSource, store, alerts, Clock.systemUTC());
    }

    /** 记录一次成功调用的首字耗时（毫秒），并根据配置更新该渠道的软降级状态。 */
    public void recordTtft(long channelId, String channelName, int ttftMs) {
        if (ttftMs < 0) return;
        BreakerSettings.SlowRouting cfg = settingsSource.current().slowRouting();
        ChannelLatencyStore.RecordResult res = store.record(channelId, ttftMs, cfg);

        if (res.newlyDegraded()) {
            String display = channelName == null || channelName.isBlank() ? "渠道 #" + channelId : channelName;
            log.warn("channel {} ({}) marked degraded due to slow TTFT: p90={}ms >= {}ms, until={}",
                    channelId, display, res.p90TtftMs(), cfg.ttftThresholdMs(), res.degradedUntil());
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("渠道", display + " (#" + channelId + ")");
            fields.put("P90 首字耗时", res.p90TtftMs() + " ms");
            fields.put("慢响应阈值", cfg.ttftThresholdMs() + " ms");
            fields.put("降权时长", cfg.degradeDuration().toSeconds() + " 秒");
            alerts.publish(new AlertEvent(
                    AlertEventType.CHANNEL_DEGRADED,
                    "channel:" + channelId,
                    "渠道响应偏慢已自动降权：" + display,
                    "最近 " + cfg.windowSize() + " 次请求 P90 首字耗时达到 " + res.p90TtftMs() + " ms，已自动降权排在健康渠道之后",
                    fields,
                    clock.instant()));
        }
    }

    /** 当前渠道是否处于慢响应降权期。 */
    public boolean isDegraded(long channelId) {
        return store.isDegraded(channelId, settingsSource.current().slowRouting());
    }

    /** 查询渠道当前的 TTFT 与降权快照，用于渠道页健康状态展示。 */
    public Snapshot snapshot(long channelId) {
        return store.snapshot(channelId, settingsSource.current().slowRouting());
    }

    /** 管理员手动恢复或渠道被删除时清除滑动窗口与降权状态。 */
    public void reset(long channelId) {
        store.reset(channelId);
    }
}
