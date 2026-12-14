package com.lynn.gateway.admin.dto;

import com.lynn.gateway.breaker.BreakerSettings;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.List;

/** 全局熔断配置（不含自定义规则），读写共用；时长都是秒。 */
public record BreakerSettingsBody(
        @Min(1) @Max(1000) int windowSize,
        @Min(1) int minimumCalls,
        @DecimalMin("1") @DecimalMax("100") float failureRateThreshold,
        @Min(1) @Max(MAX_SECONDS) int openSeconds,
        @Min(1) @Max(100) int halfOpenCalls,
        @NotNull @Valid Toggle authFailure,
        @NotNull @Valid Toggle quotaExhausted,
        @NotNull @Valid Toggle retryAfter,
        @Valid SlowRoutingBody slowRouting) {

    /** 熔断时长上限 30 天，防止填错单位。 */
    public static final int MAX_SECONDS = 30 * 24 * 3600;

    public record SlowRoutingBody(
            boolean enabled,
            @Min(500) @Max(120_000) int ttftThresholdMs,
            @Min(3) @Max(200) int windowSize,
            @Min(1) @Max(200) int minimumCalls,
            @Min(10) @Max(MAX_SECONDS) int degradeSeconds) {

        static SlowRoutingBody of(BreakerSettings.SlowRouting s) {
            return new SlowRoutingBody(s.enabled(), s.ttftThresholdMs(), s.windowSize(),
                    s.minimumCalls(), (int) s.degradeDuration().toSeconds());
        }

        BreakerSettings.SlowRouting toSlowRouting() {
            return new BreakerSettings.SlowRouting(enabled, ttftThresholdMs, windowSize,
                    minimumCalls, Duration.ofSeconds(degradeSeconds));
        }
    }

    public record Toggle(boolean enabled, @Min(1) @Max(MAX_SECONDS) int openSeconds) {

        static Toggle of(BreakerSettings.Toggle t) {
            return new Toggle(t.enabled(), (int) t.openDuration().toSeconds());
        }

        BreakerSettings.Toggle toToggle() {
            return new BreakerSettings.Toggle(enabled, Duration.ofSeconds(openSeconds));
        }
    }

    public static BreakerSettingsBody of(BreakerSettings s) {
        BreakerSettings.ErrorRate r = s.errorRate();
        return new BreakerSettingsBody(r.windowSize(), r.minimumCalls(), r.failureRateThreshold(),
                (int) r.openDuration().toSeconds(), r.halfOpenCalls(),
                Toggle.of(s.authFailure()), Toggle.of(s.quotaExhausted()), Toggle.of(s.retryAfter()),
                SlowRoutingBody.of(s.slowRouting()));
    }

    /** 不含自定义规则的那部分配置。 */
    public BreakerSettings toSettings() {
        BreakerSettings.SlowRouting slow = slowRouting == null
                ? BreakerSettings.SlowRouting.defaults() : slowRouting.toSlowRouting();
        return new BreakerSettings(
                new BreakerSettings.ErrorRate(windowSize, minimumCalls, failureRateThreshold,
                        Duration.ofSeconds(openSeconds), halfOpenCalls),
                authFailure.toToggle(), quotaExhausted.toToggle(), retryAfter.toToggle(), List.of(), slow);
    }
}
