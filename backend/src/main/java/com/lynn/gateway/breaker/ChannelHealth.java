package com.lynn.gateway.breaker;

import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

/**
 * 每个渠道一个熔断器，决定渠道当前能不能用。
 *
 * <p>熔断有两条路径：
 * <ul>
 *   <li>基础规则：最近 {@code windowSize} 次调用里错误率超过阈值，自动熔断；</li>
 *   <li>扩展规则：每次调用后把结果交给所有 {@link BreakerRule}，命中就按规则给的时长立即熔断。</li>
 * </ul>
 * 熔断到期后进入半开状态，放少量请求试探，成功就恢复，失败就重新熔断。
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

    /** 供单测直接构造单机熔断服务使用。 */
    public ChannelHealth(BreakerProperties properties, BreakerSettingsSource settings, List<BreakerRule> rules) {
        this(properties, settings, rules, new LocalChannelHealthBackend());
    }

    @Autowired
    public ChannelHealth(BreakerProperties properties, BreakerSettingsSource settings,
                         List<BreakerRule> rules, ChannelHealthBackend backend) {
        this.properties = properties;
        this.settings = settings;
        this.rules = rules;
        this.backend = backend;
        log.info("channel breaker backend={}, rules={}", backend.getClass().getSimpleName(),
                rules.stream().map(BreakerRule::name).toList());
    }

    /**
     * 申请调用一次渠道。返回 true 后必须调用 {@link #record} 或 {@link #release} 之一，
     * 否则半开状态的试探名额会被占住。
     */
    public boolean tryAcquire(long channelId) {
        return backend.tryAcquire(channelId, settings.current().errorRate());
    }

    /** 调用没有真正完成（比如调用方中途断开），不计入统计，归还名额。 */
    public void release(long channelId) {
        backend.release(channelId, settings.current().errorRate());
    }

    /**
     * 记录一次调用结果，并让所有规则判断是否需要熔断。
     *
     * @return 命中的熔断决定（多条命中时取最长的），没有命中返回 empty
     */
    public Optional<Trip> record(CallOutcome outcome) {
        return backend.record(outcome, settings.current().errorRate(), rules, properties.historySize());
    }

    /** 管理员手动恢复渠道：清掉熔断状态和统计。 */
    public void reset(long channelId) {
        backend.reset(channelId, settings.current().errorRate());
    }

    /** 渠道被删除时清理。 */
    public void forget(long channelId) {
        backend.forget(channelId, settings.current().errorRate());
    }

    public ChannelHealthStatus status(long channelId) {
        return backend.status(channelId, settings.current().errorRate());
    }
}
