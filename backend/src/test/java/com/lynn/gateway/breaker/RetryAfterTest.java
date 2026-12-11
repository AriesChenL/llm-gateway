package com.lynn.gateway.breaker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class RetryAfterTest {
    private final Instant now = Instant.parse("2026-12-11T00:00:00Z");

    @Test
    void parsesSecondsAndHttpDate() {
        assertThat(RetryAfter.parse("30", now)).isEqualTo(Duration.ofSeconds(30));
        assertThat(RetryAfter.parse("Fri, 11 Dec 2026 00:02:00 GMT", now)).isEqualTo(Duration.ofMinutes(2));
    }

    @Test
    void ignoresMissingOrMalformedValues() {
        assertThat(RetryAfter.parse(null, now)).isNull();
        assertThat(RetryAfter.parse("soon", now)).isNull();
        assertThat(RetryAfter.parse("-5", now)).isNull();
        // 过去的日期表示不用等
        assertThat(RetryAfter.parse("Thu, 10 Dec 2026 00:00:00 GMT", now)).isEqualTo(Duration.ZERO);
    }
}
