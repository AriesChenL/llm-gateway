package com.lynn.gateway.breaker;

import java.time.Instant;

/**
 * 渠道 TTFT（首字耗时）滑动窗口与软降级状态存储抽象：
 * <ul>
 *   <li>单机模式使用 {@link LocalChannelLatencyStore}（JVM 内存环形窗口）；</li>
 *   <li>Redis 多实例模式使用 {@link RedisChannelLatencyStore}（Lua 脚本原子计算 P90 并跨副本共享降权期）。</li>
 * </ul>
 */
public interface ChannelLatencyStore {

    /** 记录一次 TTFT 后的状态结果。 */
    record RecordResult(boolean newlyDegraded, Integer p90TtftMs, Instant degradedUntil, int samples) {}

    RecordResult record(long channelId, int ttftMs, BreakerSettings.SlowRouting cfg);

    boolean isDegraded(long channelId, BreakerSettings.SlowRouting cfg);

    ChannelLatencyTracker.Snapshot snapshot(long channelId, BreakerSettings.SlowRouting cfg);

    void reset(long channelId);
}
