package com.lynn.gateway.breaker;

import java.util.List;
import java.util.Optional;

/** 渠道熔断状态后端抽象：单机模式走 Resilience4j 内存，启用 Redis 时走跨实例共享状态。 */
public interface ChannelHealthBackend {

    boolean tryAcquire(long channelId, BreakerSettings.ErrorRate config);

    void release(long channelId, BreakerSettings.ErrorRate config);

    Optional<Trip> record(CallOutcome outcome, BreakerSettings.ErrorRate config,
                          List<BreakerRule> rules, int historySize);

    void reset(long channelId, BreakerSettings.ErrorRate config);

    void forget(long channelId, BreakerSettings.ErrorRate config);

    ChannelHealthStatus status(long channelId, BreakerSettings.ErrorRate config);
}
