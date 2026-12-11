package com.lynn.gateway.breaker;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 熔断配置（{@code gateway.breaker.*}）。除 {@code historySize} 外，这些只是默认值：
 * 管理员在后台保存过熔断配置后，以数据库里的为准（见 {@link BreakerSettingsSource}）。
 *
 * @param windowSize           错误率按最近多少次调用统计
 * @param minimumCalls         窗口里至少有多少次调用才开始按错误率判断
 * @param failureRateThreshold 错误率达到多少（百分比）就熔断
 * @param openDuration         按错误率熔断后多久进入半开状态
 * @param halfOpenCalls        半开状态放多少个请求试探
 * @param historySize          每个渠道保留多少条最近调用，供 {@link BreakerRule} 查看
 * @param authFailure          上游鉴权失败规则的配置
 * @param quotaExhausted       上游额度用完规则的配置
 * @param retryAfter           上游要求稍后重试规则的配置
 */
@ConfigurationProperties("gateway.breaker")
public record BreakerProperties(
        @DefaultValue("20") int windowSize,
        @DefaultValue("10") int minimumCalls,
        @DefaultValue("50") float failureRateThreshold,
        @DefaultValue("60s") Duration openDuration,
        @DefaultValue("1") int halfOpenCalls,
        @DefaultValue("50") int historySize,
        @DefaultValue AuthFailure authFailure,
        @DefaultValue QuotaExhausted quotaExhausted,
        @DefaultValue RetryAfterRule retryAfter) {

    /** 后台没保存过配置时生效的那份；默认没有自定义规则。 */
    public BreakerSettings defaults() {
        return new BreakerSettings(
                new BreakerSettings.ErrorRate(windowSize, minimumCalls, failureRateThreshold, openDuration, halfOpenCalls),
                new BreakerSettings.Toggle(true, authFailure.openDuration()),
                new BreakerSettings.Toggle(true, quotaExhausted.openDuration()),
                new BreakerSettings.Toggle(true, retryAfter.maxOpenDuration()),
                List.of());
    }

    /** @param openDuration 上游返回 401/403 后熔断多久 */
    public record AuthFailure(@DefaultValue("10m") Duration openDuration) {}

    /** @param openDuration 上游额度用完后熔断多久 */
    public record QuotaExhausted(@DefaultValue("1h") Duration openDuration) {}

    /** @param maxOpenDuration 按上游 Retry-After 熔断的最长时间，防止上游给出离谱的值 */
    public record RetryAfterRule(@DefaultValue("10m") Duration maxOpenDuration) {}
}
