package com.lynn.gateway.breaker;

import java.time.Instant;

/**
 * 渠道当前的熔断与软降级状态，给管理后台展示。
 *
 * @param state         CLOSED（正常）、OPEN（熔断中）、HALF_OPEN（试探中）
 * @param failureRate   最近窗口内的错误率（百分比）；调用次数不够时为 -1
 * @param openUntil     熔断到什么时候，未熔断时为 null
 * @param reason        最近一次熔断的原因，未熔断时为 null
 * @param degraded      是否处于 TTFT 慢响应自动降权期
 * @param p90TtftMs     最近窗口内的 P90 首字耗时（毫秒），无样本时为 null
 * @param degradedUntil 慢响应降权到期时间，未降权时为 null
 */
public record ChannelHealthStatus(long channelId, String state, float failureRate, int recentCalls,
                                  Instant openUntil, String reason,
                                  boolean degraded, Integer p90TtftMs, Instant degradedUntil) {

    public ChannelHealthStatus(long channelId, String state, float failureRate, int recentCalls,
                               Instant openUntil, String reason) {
        this(channelId, state, failureRate, recentCalls, openUntil, reason, false, null, null);
    }
}
