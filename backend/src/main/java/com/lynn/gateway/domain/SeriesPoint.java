package com.lynn.gateway.domain;

import java.math.BigDecimal;

/**
 * 趋势图的一个点：某个时间桶里某个分组的汇总。
 *
 * @param bucket 时间桶起点，已按请求的时区换算成当地时间，格式 yyyy-MM-ddTHH:mm
 * @param group  分组的值（模型名或 ID），不分组时为 null
 */
public record SeriesPoint(String bucket, String group, long requests, long errors, long inputTokens,
                          long outputTokens, long cacheReadTokens, long cacheWriteTokens, BigDecimal cost,
                          Double p50DurationMs, Double p95DurationMs, Double avgTtftMs) {}
