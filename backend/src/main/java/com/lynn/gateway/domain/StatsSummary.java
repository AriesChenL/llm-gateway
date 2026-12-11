package com.lynn.gateway.domain;

/** 当前时间段和紧挨着的上一个同等长度时间段的汇总，前端据此算环比。 */
public record StatsSummary(PeriodTotals current, PeriodTotals previous) {}
