package com.lynn.gateway.breaker;

import com.lynn.gateway.alert.AlertEvent;
import com.lynn.gateway.alert.AlertEventType;
import com.lynn.gateway.alert.AlertPublisher;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

/**
 * 每个渠道一个熔断器与软降级延迟追踪器，决定渠道当前能不能用以及是否需要降权。
 *
 * <p>单机模式使用 {@link LocalChannelHealthBackend}（Resilience4j）；
 * 配置了 Redis 时自动切换为 {@link RedisChannelHealthBackend}，实现多实例共享熔断状态、半开名额与历史记录。
 */
@Service
@EnableConfigurationProperties(BreakerProperties.class)
public class ChannelHealth {
    private static final Logger log = LoggerFactory.getLogger(ChannelHealth.class);

    private final List<BreakerRule> rules;
    private final BreakerProperties properties;
    private final BreakerSettingsSource settings;
    private final ChannelHealthBackend backend;
    private final ChannelLatencyTracker latencyTracker;
    private final AlertPublisher alerts;

    /** 供单测直接构造单机熔断服务使用。 */
    public ChannelHealth(BreakerProperties properties, BreakerSettingsSource settings, List<BreakerRule> rules) {
        this(properties, settings, rules, new LocalChannelHealthBackend(),
                new ChannelLatencyTracker(settings, new LocalChannelLatencyStore(), AlertPublisher.NOOP), AlertPublisher.NOOP);
    }

    /** 供单测指定自定义后端构造使用。 */
    public ChannelHealth(BreakerProperties properties, BreakerSettingsSource settings,
                         List<BreakerRule> rules, ChannelHealthBackend backend) {
        this(properties, settings, rules, backend,
                new ChannelLatencyTracker(settings, new LocalChannelLatencyStore(), AlertPublisher.NOOP), AlertPublisher.NOOP);
    }

    @Autowired
    public ChannelHealth(BreakerProperties properties, BreakerSettingsSource settings,
                         List<BreakerRule> rules, ChannelHealthBackend backend,
                         ChannelLatencyTracker latencyTracker, AlertPublisher alerts) {
        this.properties = properties;
        this.settings = settings;
        this.rules = rules;
        this.backend = backend;
        this.latencyTracker = latencyTracker;
        this.alerts = alerts == null ? AlertPublisher.NOOP : alerts;
        log.info("channel breaker backend={}, rules={}", backend.getClass().getSimpleName(),
                rules.stream().map(BreakerRule::name).toList());
    }

    /**
     * 申请调用一次渠道。返回 true 后必须调用 {@link #record} 或 {@link #release} 之一，
     * 否则半开状态的试探名额会被占住。
     */
    public boolean tryAcquire(long channelId) {
        return backend.acquire(channelId, settings.current().errorRate()) != ChannelHealthBackend.Admission.REJECTED;
    }

    /** 申请调用名额；渠道熔断中返回 empty。 */
    public Optional<ChannelPermit> permit(long channelId) {
        return switch (backend.acquire(channelId, settings.current().errorRate())) {
            case REJECTED -> Optional.empty();
            case ALLOWED -> Optional.of(new ChannelPermit(this, channelId, false));
            case PROBE -> Optional.of(new ChannelPermit(this, channelId, true));
        };
    }

    /** 调用没有真正完成（比如调用方中途断开），不计入统计，归还名额。 */
    public void release(long channelId) {
        backend.release(channelId, settings.current().errorRate());
    }

    /**
     * 记录一次调用结果，并让所有规则判断是否需要熔断；状态发生熔断或恢复切换时异步触发告警通知。
     */
    public Optional<Trip> record(CallOutcome outcome) {
        return record(outcome, true);
    }

    Optional<Trip> record(CallOutcome outcome, boolean probe) {
        BreakerSettings.ErrorRate errCfg = settings.current().errorRate();
        String beforeState = backend.status(outcome.channelId(), errCfg).state();
        Optional<Trip> trip = backend.record(outcome, probe, errCfg, rules, properties.historySize());
        ChannelHealthStatus after = backend.status(outcome.channelId(), errCfg);

        if (trip.isPresent() || (!"OPEN".equals(beforeState) && "OPEN".equals(after.state()))) {
            String reason = trip.map(Trip::reason).orElse(after.reason() != null ? after.reason() : "错误率超过阈值");
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("渠道 ID", "#" + outcome.channelId());
            fields.put("熔断原因", reason);
            if (outcome.status() > 0) fields.put("上游状态码", String.valueOf(outcome.status()));
            if (after.openUntil() != null) fields.put("预计试探恢复", after.openUntil().toString());
            alerts.publish(new AlertEvent(
                    AlertEventType.CHANNEL_TRIPPED,
                    "channel:" + outcome.channelId(),
                    "渠道 #" + outcome.channelId() + " 已触发熔断",
                    "触发原因：" + reason,
                    fields,
                    Instant.now()));
        } else if (!"CLOSED".equals(beforeState) && "CLOSED".equals(after.state())) {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("渠道 ID", "#" + outcome.channelId());
            fields.put("原状态", beforeState);
            alerts.publish(new AlertEvent(
                    AlertEventType.CHANNEL_RECOVERED,
                    "channel:" + outcome.channelId(),
                    "渠道 #" + outcome.channelId() + " 已自动恢复健康",
                    "半开试探成功，渠道已重新加入正常路由池",
                    fields,
                    Instant.now()));
        }
        return trip;
    }

    /** 记录成功请求的首字耗时（毫秒），供软降级感知路由动态降权。 */
    public void recordTtft(long channelId, String channelName, int ttftMs) {
        latencyTracker.recordTtft(channelId, channelName, ttftMs);
    }

    /** 管理员手动恢复渠道：清掉熔断状态、延迟降权和统计。 */
    public void reset(long channelId) {
        ChannelHealthStatus before = status(channelId);
        backend.reset(channelId, settings.current().errorRate());
        latencyTracker.reset(channelId);
        if (!"CLOSED".equals(before.state()) || before.degraded()) {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("渠道 ID", "#" + channelId);
            fields.put("操作", "管理员手动恢复");
            alerts.publish(new AlertEvent(
                    AlertEventType.CHANNEL_RECOVERED,
                    "channel:" + channelId,
                    "渠道 #" + channelId + " 已手动恢复健康",
                    "管理员已重置该渠道的熔断与慢响应降权状态",
                    fields,
                    Instant.now()));
        }
    }

    /** 渠道被删除时清理。 */
    public void forget(long channelId) {
        backend.forget(channelId, settings.current().errorRate());
        latencyTracker.reset(channelId);
    }

    public ChannelHealthStatus status(long channelId) {
        ChannelHealthStatus base = backend.status(channelId, settings.current().errorRate());
        ChannelLatencyTracker.Snapshot lat = latencyTracker.snapshot(channelId);
        return new ChannelHealthStatus(
                base.channelId(), base.state(), base.failureRate(), base.recentCalls(),
                base.openUntil(), base.reason(), lat.degraded(), lat.p90TtftMs(), lat.degradedUntil());
    }
}
