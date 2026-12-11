package com.lynn.gateway.domain;

import java.math.BigDecimal;

/** 某个渠道、某个模型在一段时间内的 trace 汇总。 */
public record ChannelModelStats(Long channelId, String model, long requests, long errors, Long avgTtftMs,
                                double p95DurationMs, long inputTokens, long outputTokens, long cacheReadTokens,
                                long cacheWriteTokens, BigDecimal cacheHitRate, BigDecimal cost) {}
