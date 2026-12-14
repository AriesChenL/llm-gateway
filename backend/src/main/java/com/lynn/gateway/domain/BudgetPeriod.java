package com.lynn.gateway.domain;

import com.lynn.gateway.common.GatewayException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.Locale;

/** API Key 预算统计周期（按 UTC 自然周期归零，TOTAL 表示累计总预算）。 */
public enum BudgetPeriod {
    DAILY("daily"),
    WEEKLY("weekly"),
    MONTHLY("monthly"),
    TOTAL("total");

    private final String code;

    BudgetPeriod(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    /** 返回当前周期的起点（含）；{@link #TOTAL} 返回 {@code null} 表示统计全部历史。 */
    public OffsetDateTime periodStart(Instant now) {
        OffsetDateTime utc = now.atOffset(ZoneOffset.UTC);
        return switch (this) {
            case DAILY -> utc.truncatedTo(ChronoUnit.DAYS);
            case WEEKLY -> utc.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).truncatedTo(ChronoUnit.DAYS);
            case MONTHLY -> utc.withDayOfMonth(1).truncatedTo(ChronoUnit.DAYS);
            case TOTAL -> null;
        };
    }

    public static BudgetPeriod fromCode(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "daily" -> DAILY;
            case "weekly" -> WEEKLY;
            case "monthly" -> MONTHLY;
            case "total" -> TOTAL;
            default -> throw GatewayException.badRequest("budgetPeriod must be daily, weekly, monthly or total");
        };
    }
}
