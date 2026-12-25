package com.lynn.gateway.breaker;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** 渠道熔断状态后端抽象：单机模式走 Resilience4j 内存，启用 Redis 时走跨实例共享状态。 */
public interface ChannelHealthBackend {
    /** 试探名额的最长占用时间；持有者崩溃或漏还后，靠它让渠道重新获得试探机会。 */
    Duration PROBE_LEASE = Duration.ofMinutes(2);

    enum Admission { REJECTED, ALLOWED, PROBE }

    /** 半开状态下拿到试探名额返回 {@link Admission#PROBE}；名额长时间没有结果会自动失效。 */
    Admission acquire(long channelId, BreakerSettings.ErrorRate config);

    void release(long channelId, BreakerSettings.ErrorRate config);

    /** @param probe 是否是半开试探的结果；熔断前发出、现在才结束的老请求不能决定是否恢复 */
    Optional<Trip> record(CallOutcome outcome, boolean probe, BreakerSettings.ErrorRate config,
                          List<BreakerRule> rules, int historySize);

    void reset(long channelId, BreakerSettings.ErrorRate config);

    void forget(long channelId, BreakerSettings.ErrorRate config);

    ChannelHealthStatus status(long channelId, BreakerSettings.ErrorRate config);
}
