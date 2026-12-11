package com.lynn.gateway.breaker;

import java.time.Instant;

/**
 * 渠道当前的熔断状态，给管理后台展示。
 *
 * @param state       CLOSED（正常）、OPEN（熔断中）、HALF_OPEN（试探中）
 * @param failureRate 最近窗口内的错误率（百分比）；调用次数不够时为 -1
 * @param openUntil   熔断到什么时候，未熔断时为 null
 * @param reason      最近一次熔断的原因，未熔断时为 null
 */
public record ChannelHealthStatus(long channelId, String state, float failureRate, int recentCalls,
                                  Instant openUntil, String reason) {}
