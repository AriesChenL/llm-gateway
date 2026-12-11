package com.lynn.gateway.breaker;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

/**
 * 每个渠道一个熔断器（Resilience4j），决定渠道当前能不能用。
 *
 * <p>熔断有两条路径：
 * <ul>
 *   <li>基础规则：最近 {@code windowSize} 次调用里错误率超过阈值，由 Resilience4j 自动熔断；</li>
 *   <li>扩展规则：每次调用后把结果交给所有 {@link BreakerRule}，命中就按规则给的时长立即熔断。</li>
 * </ul>
 * 熔断到期后进入半开状态，放少量请求试探，成功就恢复，失败就重新熔断。
 *
 * <p>配置来自 {@link BreakerSettingsSource}，后台修改后不用重启：错误率相关的参数变了就整组重建熔断器
 * （统计清零，正在熔断的渠道保持熔断到原定时间），规则的开关和时长每次判断时现读。
 *
 * <p>状态只存在本实例内存里，多实例部署时各实例各自判断。
 */
@Service
@EnableConfigurationProperties(BreakerProperties.class)
public class ChannelHealth {
    private static final Logger log = LoggerFactory.getLogger(ChannelHealth.class);

    private final List<BreakerRule> rules;
    private final BreakerProperties properties;
    private final BreakerSettingsSource settings;
    private volatile Breakers breakers;
    private final Map<Long, History> histories = new ConcurrentHashMap<>();
    private final Map<Long, TripInfo> trips = new ConcurrentHashMap<>();

    private record TripInfo(String reason, Instant until) {}

    /** 按某一份错误率配置建出来的熔断器，配置变了就整组换掉。 */
    private record Breakers(BreakerSettings.ErrorRate config, CircuitBreakerRegistry registry) {}

    /** 交给 Resilience4j 记录失败用的异常，只携带描述，不需要堆栈。 */
    private static final class UpstreamFault extends RuntimeException {
        UpstreamFault(String message) {
            super(message, null, false, false);
        }
    }

    public ChannelHealth(BreakerProperties properties, BreakerSettingsSource settings, List<BreakerRule> rules) {
        this.properties = properties;
        this.settings = settings;
        this.rules = rules;
        this.breakers = build(settings.current().errorRate());
        log.info("channel breaker rules: {}", rules.stream().map(BreakerRule::name).toList());
    }

    /**
     * 申请调用一次渠道。返回 true 后必须调用 {@link #record} 或 {@link #release} 之一，
     * 否则半开状态的试探名额会被占住。
     */
    public boolean tryAcquire(long channelId) {
        return breaker(channelId).tryAcquirePermission();
    }

    /** 调用没有真正完成（比如调用方中途断开），不计入统计，归还名额。 */
    public void release(long channelId) {
        breaker(channelId).releasePermission();
    }

    /**
     * 记录一次调用结果，并让所有规则判断是否需要熔断。
     *
     * @return 命中的熔断决定（多条命中时取最长的），没有命中返回 empty
     */
    public Optional<Trip> record(CallOutcome outcome) {
        long id = outcome.channelId();
        History history = histories.computeIfAbsent(id, k -> new History(properties.historySize()));
        history.add(outcome);

        CircuitBreaker breaker = breaker(id);
        long nanos = outcome.elapsed().toNanos();
        if (outcome.channelFault()) {
            breaker.onError(nanos, TimeUnit.NANOSECONDS, new UpstreamFault(describe(outcome)));
        } else {
            breaker.onSuccess(nanos, TimeUnit.NANOSECONDS);
        }

        Optional<Trip> trip = rules.stream()
                .map(rule -> rule.evaluate(outcome, history))
                .flatMap(Optional::stream)
                .max(Comparator.comparing(Trip::openFor));
        if (trip.isPresent()) {
            open(id, breaker, trip.get());
        } else if (breaker.getState() == CircuitBreaker.State.OPEN) {
            TripInfo previous = trips.get(id);
            if (previous == null || previous.until().isBefore(Instant.now())) {
                // 熔断器自己转成了 OPEN：要么错误率超过阈值，要么到期后的试探又失败了
                String reason = previous == null
                        ? String.format("最近 %d 次调用错误率 %.0f%%，超过阈值 %.0f%%",
                                breaker.getMetrics().getNumberOfBufferedCalls(), breaker.getMetrics().getFailureRate(),
                                breaker.getCircuitBreakerConfig().getFailureRateThreshold())
                        : "熔断到期后试探仍失败（" + describe(outcome) + "），继续熔断；上次原因：" + previous.reason();
                trips.put(id, new TripInfo(reason, Instant.now().plus(breakers.config().openDuration())));
                log.warn("channel {} opened: {}", id, reason);
            }
        } else if (breaker.getState() == CircuitBreaker.State.CLOSED) {
            trips.remove(id);
        }
        return trip;
    }

    /** 管理员手动恢复渠道：清掉熔断状态和统计。 */
    public void reset(long channelId) {
        breaker(channelId).reset();
        trips.remove(channelId);
        histories.remove(channelId);
    }

    /** 渠道被删除时清理。 */
    public void forget(long channelId) {
        breakers().registry().remove(name(channelId));
        trips.remove(channelId);
        histories.remove(channelId);
    }

    public ChannelHealthStatus status(long channelId) {
        CircuitBreaker breaker = breaker(channelId);
        CircuitBreaker.State state = breaker.getState();
        TripInfo trip = state == CircuitBreaker.State.CLOSED ? null : trips.get(channelId);
        return new ChannelHealthStatus(channelId, state.name(), breaker.getMetrics().getFailureRate(),
                breaker.getMetrics().getNumberOfBufferedCalls(),
                trip == null ? null : trip.until(), trip == null ? null : trip.reason());
    }

    private void open(long id, CircuitBreaker breaker, Trip trip) {
        Instant until = Instant.now().plus(trip.openFor());
        TripInfo current = trips.get(id);
        // 已经熔断到更晚的时间了，不要缩短
        if (breaker.getState() == CircuitBreaker.State.OPEN && current != null && current.until().isAfter(until)) return;
        breaker.transitionToOpenStateFor(trip.openFor());
        trips.put(id, new TripInfo(trip.reason(), until));
        log.warn("channel {} opened for {}: {}", id, trip.openFor(), trip.reason());
    }

    private CircuitBreaker breaker(long channelId) {
        return breakers().registry().circuitBreaker(name(channelId));
    }

    /**
     * 错误率配置变了就重建熔断器，没熔断完的渠道在新熔断器上接着熔断到原定时间。
     * shortcut: 重建那一刻在途请求的许可记在旧熔断器上，结果会记到新熔断器，只影响一次统计；配置改动很少，不值得做交接。
     */
    private Breakers breakers() {
        BreakerSettings.ErrorRate wanted = settings.current().errorRate();
        Breakers current = breakers;
        if (current.config().equals(wanted)) return current;
        synchronized (this) {
            if (breakers.config().equals(wanted)) return breakers;
            Breakers rebuilt = build(wanted);
            Instant now = Instant.now();
            trips.forEach((id, trip) -> {
                if (trip.until().isAfter(now)) {
                    rebuilt.registry().circuitBreaker(name(id)).transitionToOpenStateFor(Duration.between(now, trip.until()));
                }
            });
            log.info("breaker config changed to {}, breakers rebuilt", wanted);
            breakers = rebuilt;
            return rebuilt;
        }
    }

    private static Breakers build(BreakerSettings.ErrorRate config) {
        return new Breakers(config, CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .slidingWindow(config.windowSize(), config.minimumCalls(),
                        CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .failureRateThreshold(config.failureRateThreshold())
                .waitDurationInOpenState(config.openDuration())
                .permittedNumberOfCallsInHalfOpenState(config.halfOpenCalls())
                // 不用后台线程转半开：到期后第一个请求来时再转
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .build()));
    }

    private static String name(long channelId) {
        return "channel-" + channelId;
    }

    private static String describe(CallOutcome o) {
        return o.failure() != CallOutcome.Failure.NONE ? o.failure().name() : "HTTP " + o.status();
    }

    /** 固定长度的最近调用记录，超出后丢弃最旧的。 */
    private static final class History implements CallHistory {
        private final int capacity;
        private final Deque<CallOutcome> outcomes = new ArrayDeque<>();

        History(int capacity) {
            this.capacity = capacity;
        }

        synchronized void add(CallOutcome outcome) {
            if (outcomes.size() == capacity) outcomes.removeFirst();
            outcomes.addLast(outcome);
        }

        @Override
        public synchronized List<CallOutcome> recent() {
            return List.copyOf(outcomes);
        }
    }
}
