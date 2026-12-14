package com.lynn.gateway.entity;

import com.lynn.gateway.breaker.BreakerSettings;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;

/** 后台保存的全局熔断配置，表里最多一行（id 固定为 1）。时长都按秒存。 */
@Entity
@Table(name = "breaker_settings")
public class BreakerSettingsEntity {
    public static final int ID = 1;

    @Id
    private Integer id = ID;
    private int windowSize;
    private int minimumCalls;
    private float failureRateThreshold;
    private int openSeconds;
    private int halfOpenCalls;
    private boolean authFailureEnabled;
    private int authFailureOpenSeconds;
    private boolean quotaExhaustedEnabled;
    private int quotaExhaustedOpenSeconds;
    private boolean retryAfterEnabled;
    private int retryAfterMaxSeconds;
    private boolean slowRoutingEnabled = true;
    private int slowTtftThresholdMs = 5000;
    private int slowWindowSize = 20;
    private int slowMinimumCalls = 5;
    private int slowDegradeSeconds = 120;
    private OffsetDateTime updatedAt;

    protected BreakerSettingsEntity() {}

    /** 用一份配置（不含自定义规则）新建或覆盖这一行。 */
    public static BreakerSettingsEntity of(BreakerSettings s) {
        BreakerSettingsEntity e = new BreakerSettingsEntity();
        e.windowSize = s.errorRate().windowSize();
        e.minimumCalls = s.errorRate().minimumCalls();
        e.failureRateThreshold = s.errorRate().failureRateThreshold();
        e.openSeconds = seconds(s.errorRate().openDuration());
        e.halfOpenCalls = s.errorRate().halfOpenCalls();
        e.authFailureEnabled = s.authFailure().enabled();
        e.authFailureOpenSeconds = seconds(s.authFailure().openDuration());
        e.quotaExhaustedEnabled = s.quotaExhausted().enabled();
        e.quotaExhaustedOpenSeconds = seconds(s.quotaExhausted().openDuration());
        e.retryAfterEnabled = s.retryAfter().enabled();
        e.retryAfterMaxSeconds = seconds(s.retryAfter().openDuration());
        BreakerSettings.SlowRouting slow = s.slowRouting();
        e.slowRoutingEnabled = slow.enabled();
        e.slowTtftThresholdMs = slow.ttftThresholdMs();
        e.slowWindowSize = slow.windowSize();
        e.slowMinimumCalls = slow.minimumCalls();
        e.slowDegradeSeconds = seconds(slow.degradeDuration());
        e.updatedAt = OffsetDateTime.now();
        return e;
    }

    public BreakerSettings toSettings(List<BreakerSettings.CustomRule> customRules) {
        return new BreakerSettings(
                new BreakerSettings.ErrorRate(windowSize, minimumCalls, failureRateThreshold,
                        Duration.ofSeconds(openSeconds), halfOpenCalls),
                new BreakerSettings.Toggle(authFailureEnabled, Duration.ofSeconds(authFailureOpenSeconds)),
                new BreakerSettings.Toggle(quotaExhaustedEnabled, Duration.ofSeconds(quotaExhaustedOpenSeconds)),
                new BreakerSettings.Toggle(retryAfterEnabled, Duration.ofSeconds(retryAfterMaxSeconds)),
                customRules,
                new BreakerSettings.SlowRouting(slowRoutingEnabled, slowTtftThresholdMs, slowWindowSize,
                        slowMinimumCalls, Duration.ofSeconds(slowDegradeSeconds)));
    }

    private static int seconds(Duration d) {
        return Math.toIntExact(d.toSeconds());
    }
}
