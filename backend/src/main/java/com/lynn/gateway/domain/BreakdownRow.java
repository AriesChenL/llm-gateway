package com.lynn.gateway.domain;

import java.math.BigDecimal;

/** 某个分组在一段时间内的汇总，用于排行。{@code cacheHitRate} 在没有输入 token 时为 null。 */
public record BreakdownRow(String group, long requests, long errors, long inputTokens, long outputTokens,
                           long cacheReadTokens, long cacheWriteTokens, BigDecimal cost, BigDecimal cacheHitRate,
                           Double p95DurationMs, Double avgTtftMs) {}
