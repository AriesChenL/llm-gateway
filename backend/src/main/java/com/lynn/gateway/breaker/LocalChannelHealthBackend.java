package com.lynn.gateway.breaker;

import com.lynn.gateway.cluster.RedisEnabledCondition;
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
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/** 单机内存渠道熔断实现（基于 Resilience4j CircuitBreaker）。 */
@Component
@Conditional(RedisEnabledCondition.Disabled.class)
public class LocalChannelHealthBackend implements ChannelHealthBackend {
    private static final Logger log = LoggerFactory.getLogger(LocalChannelHealthBackend.class);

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

    @Override
    public Admission acquire(long channelId, BreakerSettings.ErrorRate config) {
        CircuitBreaker breaker = breaker(channelId, config);
        if (!breaker.tryAcquirePermission()) return Admission.REJECTED;
        return breaker.getState() == CircuitBreaker.State.HALF_OPEN ? Admission.PROBE : Admission.ALLOWED;
    }

    @Override
    public void release(long channelId, BreakerSettings.ErrorRate config) {
        breaker(channelId, config).releasePermission();
    }

    @Override
    public Optional<Trip> record(CallOutcome outcome, boolean probe, BreakerSettings.ErrorRate config,
                                 List<BreakerRule> rules, int historySize) {
        long id = outcome.channelId();
        History history = histories.computeIfAbsent(id, _ -> new History(historySize));
        history.add(outcome);

        Breakers active = breakers(config);
        CircuitBreaker breaker = active.registry().circuitBreaker(name(id));
        long nanos = outcome.elapsed().toNanos();
        if (!probe && breaker.getState() == CircuitBreaker.State.HALF_OPEN) {
            return Optional.empty();
        }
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
                trips.put(id, new TripInfo(reason, Instant.now().plus(active.config().openDuration())));
                log.warn("channel {} opened: {}", id, reason);
            }
        } else if (breaker.getState() == CircuitBreaker.State.CLOSED) {
            trips.remove(id);
        }
        return trip;
    }

    @Override
    public void reset(long channelId, BreakerSettings.ErrorRate config) {
        breaker(channelId, config).reset();
        trips.remove(channelId);
        histories.remove(channelId);
    }

    @Override
    public void forget(long channelId, BreakerSettings.ErrorRate config) {
        breakers(config).registry().remove(name(channelId));
        trips.remove(channelId);
        histories.remove(channelId);
    }

    @Override
    public ChannelHealthStatus status(long channelId, BreakerSettings.ErrorRate config) {
        CircuitBreaker breaker = breaker(channelId, config);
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

    private CircuitBreaker breaker(long channelId, BreakerSettings.ErrorRate config) {
        return breakers(config).registry().circuitBreaker(name(channelId));
    }

    /**
     * 错误率配置变了就重建熔断器，没熔断完的渠道在新熔断器上接着熔断到原定时间。
     * shortcut: 重建那一刻在途请求的许可记在旧熔断器上，结果会记到新熔断器，只影响一次统计；配置改动很少，不值得做交接。
     */
    private Breakers breakers(BreakerSettings.ErrorRate wanted) {
        Breakers current = breakers;
        if (current != null && current.config().equals(wanted)) return current;
        synchronized (this) {
            if (breakers != null && breakers.config().equals(wanted)) return breakers;
            boolean initial = breakers == null;
            Breakers rebuilt = build(wanted);
            Instant now = Instant.now();
            trips.forEach((id, trip) -> {
                if (trip.until().isAfter(now)) {
                    rebuilt.registry().circuitBreaker(name(id)).transitionToOpenStateFor(Duration.between(now, trip.until()));
                }
            });
            if (!initial) {
                log.info("breaker config changed to {}, breakers rebuilt", wanted);
            }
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
                .maxWaitDurationInHalfOpenState(PROBE_LEASE)
                // 不用后台线程转半开：到期后第一个请求来时再转
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .build()));
    }

    private static String name(long channelId) {
        return "channel-" + channelId;
    }

    static String describe(CallOutcome o) {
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
