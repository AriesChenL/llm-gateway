package com.lynn.gateway.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.alert.RedisAlertCooldownStore;
import com.lynn.gateway.breaker.BreakerProperties;
import com.lynn.gateway.breaker.BreakerRule;
import com.lynn.gateway.breaker.BreakerSettings;
import com.lynn.gateway.breaker.CallHistory;
import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.ChannelHealthBackend;
import com.lynn.gateway.breaker.ChannelPermit;
import com.lynn.gateway.breaker.RedisChannelHealthBackend;
import com.lynn.gateway.breaker.RedisChannelLatencyStore;
import com.lynn.gateway.breaker.Trip;
import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.ratelimit.KeyRateLimiter;
import com.lynn.gateway.ratelimit.RedisRateLimitStore;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisServerCommands;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * 基于真实 Redis 容器验证多实例协同能力：
 * 1) 分布式限流共享与动态上限立即生效；
 * 2) 多副本共享熔断状态、半开试探名额互斥、跨副本调用历史与手动恢复；
 * 3) Pub/Sub 集群缓存失效与配置重载广播（忽略本机回环）。
 */
class RedisClusterIntegrationTest {
    private static final Duration OPEN = Duration.ofMillis(300);

    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7")
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;
    private static RedisProperties redisProps;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @BeforeAll
    static void startRedis() {
        REDIS.start();
        String url = "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379);
        redisProps = new RedisProperties(true, url, "llmgw-test", Duration.ofSeconds(2), false);
        connectionFactory = GatewayRedisConfiguration.createConnectionFactory(redisProps);
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
    }

    @AfterAll
    static void stopRedis() {
        if (connectionFactory != null) connectionFactory.destroy();
        REDIS.stop();
    }

    @BeforeEach
    void flush() {
        redisTemplate.execute((RedisCallback<Void>) conn -> {
            conn.serverCommands().flushDb(RedisServerCommands.FlushOption.SYNC);
            return null;
        });
    }

    private static BreakerProperties breakerProps() {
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

    private static BreakerRule teapotRule(Duration openFor) {
        return new BreakerRule() {
            public String name() { return "teapot"; }

            public Optional<Trip> evaluate(CallOutcome o, CallHistory h) {
                return o.status() == 418 ? Optional.of(new Trip(openFor, "teapot")) : Optional.empty();
            }
        };
    }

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

    private ChannelHealth newNodeHealth(BreakerProperties props, Supplier<BreakerSettings> source,
                                        List<BreakerRule> rules) {
        return new ChannelHealth(props, source::get, rules,
                new RedisChannelHealthBackend(redisTemplate, redisProps, new RedisFailover(redisProps), JSON));
    }

    @Test
    void rateLimiterSharesQuotaAcrossInstancesAndAppliesChangedLimitImmediately() {
        KeyRateLimiter nodeA = new KeyRateLimiter(new RedisRateLimitStore(redisTemplate, redisProps, new RedisFailover(redisProps)));
        KeyRateLimiter nodeB = new KeyRateLimiter(new RedisRateLimitStore(redisTemplate, redisProps, new RedisFailover(redisProps)));

        ApiKey key = new ApiKey(101, 1, 2);
        // 节点 A 消耗 1 次，节点 B 消耗 1 次，配额用尽
        assertThat(nodeA.tryAcquire(key)).isEmpty();
        assertThat(nodeB.tryAcquire(key)).isEmpty();
        assertThat(nodeA.tryAcquire(key)).get()
                .satisfies(wait -> assertThat(wait).isPositive().isLessThanOrEqualTo(Duration.ofMinutes(1)));
        assertThat(nodeB.tryAcquire(key)).isPresent();

        // 管理员调高上限到 4：两个节点立刻放行，无需等待窗口过期
        ApiKey raised = new ApiKey(101, 1, 4);
        assertThat(nodeB.tryAcquire(raised)).isEmpty();
        assertThat(nodeA.tryAcquire(raised)).isEmpty();

        // 设为不限流
        ApiKey unlimited = new ApiKey(101, 1, null);
        assertThat(nodeA.tryAcquire(unlimited)).isEmpty();
        assertThat(nodeB.tryAcquire(unlimited)).isEmpty();
    }

    @Test
    void breakerErrorRateAndCustomRulesAndHalfOpenProbesShareAcrossInstances() throws Exception {
        BreakerProperties props = breakerProps();
        ChannelHealth nodeA = newNodeHealth(props, props::defaults, List.of(teapotRule(Duration.ofMillis(220))));
        ChannelHealth nodeB = newNodeHealth(props, props::defaults, List.of(teapotRule(Duration.ofMillis(220))));

        // 跨节点累计错误率：A 报 2 次成功，B 报 2 次 502 -> 4 次里 50% 失败，两节点都看到 OPEN
        nodeA.record(ok(1));
        nodeA.record(ok(1));
        nodeB.record(status(1, 500));
        assertThat(nodeA.tryAcquire(1)).isTrue();
        nodeB.record(status(1, 502));

        assertThat(nodeA.tryAcquire(1)).isFalse();
        assertThat(nodeB.tryAcquire(1)).isFalse();
        assertThat(nodeA.status(1).state()).isEqualTo("OPEN");
        assertThat(nodeB.status(1).reason()).contains("错误率 50%");

        // 节点 A 手动恢复 -> 节点 B 立即恢复
        nodeA.reset(1);
        assertThat(nodeB.tryAcquire(1)).isTrue();
        assertThat(nodeB.status(1).state()).isEqualTo("CLOSED");

        // 节点 A 触发自定义规则 -> 节点 B 立即熔断
        assertThat(nodeA.record(status(2, 418))).isPresent();
        assertThat(nodeB.tryAcquire(2)).isFalse();
        assertThat(nodeB.status(2).reason()).isEqualTo("teapot");

        // 到期后跨集群只允许 1 个半开试探名额
        Thread.sleep(270);
        assertThat(nodeB.tryAcquire(2)).isTrue();
        assertThat(nodeA.tryAcquire(2)).isFalse();

        // 归还名额后另一节点可接手试探
        nodeB.release(2);
        assertThat(nodeA.tryAcquire(2)).isTrue();
        assertThat(nodeB.tryAcquire(2)).isFalse();

        // 试探成功后两节点都回到 CLOSED
        nodeA.record(ok(2));
        assertThat(nodeB.status(2).state()).isEqualTo("CLOSED");
        assertThat(nodeB.tryAcquire(2)).isTrue();
    }

    @Test
    void failedHalfOpenProbeReopensAcrossInstances() throws Exception {
        BreakerProperties props = breakerProps();
        ChannelHealth nodeA = newNodeHealth(props, props::defaults, List.of(teapotRule(Duration.ofMillis(120))));
        ChannelHealth nodeB = newNodeHealth(props, props::defaults, List.of(teapotRule(Duration.ofMillis(120))));

        nodeA.record(status(3, 418));
        Thread.sleep(160);
        assertThat(nodeB.tryAcquire(3)).isTrue();
        nodeB.record(status(3, 503));

        assertThat(nodeA.status(3).state()).isEqualTo("OPEN");
        assertThat(nodeA.status(3).reason()).contains("试探仍失败");
        assertThat(nodeA.tryAcquire(3)).isFalse();
    }

    @Test
    void statefulHistoryRulesWorkAcrossInstances() {
        BreakerProperties props = breakerProps();
        ChannelHealth nodeA = newNodeHealth(props, props::defaults, List.of(THREE_TIMEOUTS));
        ChannelHealth nodeB = newNodeHealth(props, props::defaults, List.of(THREE_TIMEOUTS));

        nodeA.record(timeout(7));
        nodeB.record(timeout(7));
        assertThat(nodeA.status(7).state()).isEqualTo("CLOSED");
        assertThat(nodeA.record(timeout(7))).get().extracting(Trip::reason).isEqualTo("连续 3 次超时");
        assertThat(nodeB.tryAcquire(7)).isFalse();
        // 历史按渠道隔离
        nodeA.record(timeout(8));
        assertThat(nodeB.status(8).state()).isEqualTo("CLOSED");
    }

    @Test
    void errorRateConfigChangeKeepsUnexpiredOpenChannelsOpen() {
        BreakerProperties props = breakerProps();
        AtomicReference<BreakerSettings> current = new AtomicReference<>(props.defaults());
        ChannelHealth nodeA = newNodeHealth(props, current::get, List.of(teapotRule(Duration.ofSeconds(10))));
        ChannelHealth nodeB = newNodeHealth(props, current::get, List.of(teapotRule(Duration.ofSeconds(10))));

        nodeA.record(status(9, 418));
        assertThat(nodeB.tryAcquire(9)).isFalse();

        BreakerSettings s = current.get();
        current.set(new BreakerSettings(new BreakerSettings.ErrorRate(2, 2, 50, OPEN, 1),
                s.authFailure(), s.quotaExhausted(), s.retryAfter(), s.customRules()));

        // 原已熔断渠道继续保持熔断
        assertThat(nodeB.tryAcquire(9)).isFalse();
        assertThat(nodeB.status(9).reason()).isEqualTo("teapot");

        // 新配置下 2 次错 1 次即达 50% 熔断
        nodeA.record(status(10, 500));
        nodeB.record(ok(10));
        assertThat(nodeA.status(10).state()).isEqualTo("OPEN");
        assertThat(nodeA.status(10).reason()).contains("最近 2 次");
    }

    @Test
    void clusterBroadcasterDeliversEventsToOtherInstancesAndSkipsSelfEcho() throws Exception {
        RedisClusterBroadcaster nodeA = new RedisClusterBroadcaster(redisTemplate, redisProps);
        RedisClusterBroadcaster nodeB = new RedisClusterBroadcaster(redisTemplate, redisProps);

        CountDownLatch receivedByB = new CountDownLatch(1);
        AtomicReference<String> deliveredPayload = new AtomicReference<>();

        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener((msg, _) -> {
            String body = new String(msg.getBody(), StandardCharsets.UTF_8);
            if (!body.startsWith(nodeB.instanceId() + "|")) {
                deliveredPayload.set(body);
                receivedByB.countDown();
            }
        }, ChannelTopic.of(nodeB.channel()));
        container.afterPropertiesSet();
        container.start();

        try {
            // 等待订阅就绪
            Thread.sleep(100);
            nodeA.publish(ClusterEvent.CATALOG_MODELS);
            assertThat(receivedByB.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(deliveredPayload.get()).isEqualTo(nodeA.instanceId() + "|CATALOG_MODELS");
        } finally {
            container.stop();
            container.destroy();
        }
    }

    @Test
    void tpmRateLimitLatencyDegradationAndAlertCooldownShareAcrossInstances() {
        // 1. 跨实例 TPM 限流共享
        RedisRateLimitStore rlA = new RedisRateLimitStore(redisTemplate, redisProps, new RedisFailover(redisProps));
        RedisRateLimitStore rlB = new RedisRateLimitStore(redisTemplate, redisProps, new RedisFailover(redisProps));
        assertThat(rlA.checkTpm(201, 1000)).isEmpty();
        rlA.recordTokens(201, 1000, 600);
        assertThat(rlB.checkTpm(201, 1000)).isEmpty();
        rlB.recordTokens(201, 1000, 500);
        assertThat(rlA.checkTpm(201, 1000)).isPresent();
        assertThat(rlB.checkTpm(201, 1000)).isPresent();
        // 调高上限后立即放行
        assertThat(rlA.checkTpm(201, 5000)).isEmpty();

        // 2. 跨实例慢渠道 TTFT 软降级、滞后恢复与手动重置
        RedisChannelLatencyStore latA = new RedisChannelLatencyStore(redisTemplate, redisProps, new RedisFailover(redisProps));
        RedisChannelLatencyStore latB = new RedisChannelLatencyStore(redisTemplate, redisProps, new RedisFailover(redisProps));
        BreakerSettings.SlowRouting cfg = new BreakerSettings.SlowRouting(true, 3000, 4, 3, Duration.ofMinutes(2));

        assertThat(latA.record(55, 3500, cfg).newlyDegraded()).isFalse();
        assertThat(latB.record(55, 4200, cfg).newlyDegraded()).isFalse();
        var third = latA.record(55, 5000, cfg);
        assertThat(third.newlyDegraded()).isTrue();
        assertThat(third.p90TtftMs()).isEqualTo(5000);
        // 节点 B 立即感知到软降级与 P90
        assertThat(latB.isDegraded(55, cfg)).isTrue();
        assertThat(latB.snapshot(55, cfg).degraded()).isTrue();
        assertThat(latB.snapshot(55, cfg).p90TtftMs()).isEqualTo(5000);

        // 连续快响应拉低 P90 至阈值 80%（2400ms）以下，提前自动恢复
        latA.record(55, 500, cfg);
        latB.record(55, 600, cfg);
        latA.record(55, 700, cfg);
        latB.record(55, 800, cfg);
        assertThat(latA.isDegraded(55, cfg)).isFalse();
        assertThat(latB.isDegraded(55, cfg)).isFalse();

        // 再次降权后，节点 A 手动 reset，节点 B 立即恢复
        latA.record(56, 4000, cfg);
        latB.record(56, 4500, cfg);
        latA.record(56, 5000, cfg);
        assertThat(latB.isDegraded(56, cfg)).isTrue();
        latA.reset(56);
        assertThat(latB.isDegraded(56, cfg)).isFalse();

        // 3. 跨实例告警防刷屏互斥
        RedisAlertCooldownStore cdA = new RedisAlertCooldownStore(redisTemplate, redisProps, new RedisFailover(redisProps));
        RedisAlertCooldownStore cdB = new RedisAlertCooldownStore(redisTemplate, redisProps, new RedisFailover(redisProps));
        assertThat(cdA.tryAcquire("1:channel_tripped:channel:55", 60)).isTrue();
        assertThat(cdB.tryAcquire("1:channel_tripped:channel:55", 60)).isFalse();
        assertThat(cdB.tryAcquire("1:channel_tripped:channel:56", 60)).isTrue();
    }

    @Test
    void aProbeHeldByACrashedInstanceIsTakenOverAfterItsLease() throws Exception {
        BreakerProperties props = breakerProps();
        ChannelHealth crashed = newNodeHealth(props, props::defaults, List.of(teapotRule(Duration.ofMillis(100))));
        ChannelHealth survivor = newNodeHealth(props, props::defaults, List.of(teapotRule(Duration.ofMillis(100))));
        crashed.record(status(9, 418));
        Thread.sleep(130);
        assertThat(crashed.permit(9)).isPresent(); // 拿到名额后再也没有结果
        assertThat(survivor.permit(9)).isEmpty();

        long expired = System.currentTimeMillis() - ChannelHealthBackend.PROBE_LEASE.toMillis() - 5_000;
        redisTemplate.opsForHash().put(redisProps.key("cb:9:state"), "probeAtMs", Long.toString(expired));

        assertThat(survivor.permit(9)).isPresent();
        assertThat(crashed.permit(9)).isEmpty();
    }

    @Test
    void aSlowRequestFromBeforeTheTripCannotCloseTheBreaker() throws Exception {
        BreakerProperties props = breakerProps();
        ChannelHealth health = newNodeHealth(props, props::defaults, List.of(teapotRule(Duration.ofMillis(100))));
        ChannelPermit old = health.permit(10).orElseThrow();
        health.record(status(10, 418));
        Thread.sleep(130);
        ChannelPermit probe = health.permit(10).orElseThrow();

        old.record(ok(10));
        assertThat(health.status(10).state()).isEqualTo("HALF_OPEN");

        probe.contentStarted(200, Duration.ofMillis(5));
        assertThat(health.status(10).state()).isEqualTo("CLOSED");
    }

    @Test
    void redisOutageIsPaidForOnceNotOnEveryCommand() {
        RedisProperties open = new RedisProperties(true, "redis://127.0.0.1:1", "x", Duration.ofMillis(200), true);
        RedisFailover failover = new RedisFailover(open);
        java.util.concurrent.atomic.AtomicInteger redisCalls = new java.util.concurrent.atomic.AtomicInteger();
        for (int i = 0; i < 5; i++) {
            String got = failover.call("test", () -> {
                redisCalls.incrementAndGet();
                throw new org.springframework.dao.QueryTimeoutException("down");
            }, () -> "local");
            assertThat(got).isEqualTo("local");
        }
        assertThat(redisCalls).hasValue(1);
    }
}
