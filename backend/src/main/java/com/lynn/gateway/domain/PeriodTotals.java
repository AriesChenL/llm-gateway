package com.lynn.gateway.domain;

import java.math.BigDecimal;

/** 一段时间内的汇总，看板用来算环比。 */
public record PeriodTotals(long requests, long errors, long inputTokens, long outputTokens, long cacheReadTokens,
                           long cacheWriteTokens, BigDecimal cost) {}
