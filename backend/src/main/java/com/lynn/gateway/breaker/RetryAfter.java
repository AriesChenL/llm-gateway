package com.lynn.gateway.breaker;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/** 解析 HTTP Retry-After 头：既可能是秒数，也可能是 HTTP 日期。 */
public final class RetryAfter {
    private RetryAfter() {}

    /** @return 需要等待的时长；头不存在或格式不对时返回 null */
    public static Duration parse(String header, Instant now) {
        if (header == null || header.isBlank()) return null;
        String value = header.trim();
        try {
            long seconds = Long.parseLong(value);
            return seconds >= 0 ? Duration.ofSeconds(seconds) : null;
        } catch (NumberFormatException ignored) {
            // 不是秒数，继续按 HTTP 日期解析
        }
        try {
            Instant until = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return until.isAfter(now) ? Duration.between(now, until) : Duration.ZERO;
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
