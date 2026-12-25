package com.lynn.gateway.billing;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 计费与 Trace 结算热路径配置：
 * <ul>
 *   <li>{@code asyncSettle}：是否异步批量刷盘扣费与写入 {@code request_logs}（默认开启，显著降低单用户行锁争用与 p99 延迟）；</li>
 *   <li>{@code batchSize} / {@code flushInterval}：每批合并刷盘的最大条数与等待窗口；</li>
 *   <li>{@code queueCapacity}：有界内存队列容量，满载时自动回退同步落库防止 OOM；</li>
 *   <li>{@code accountCacheTtl}：用户余额与倍率极短本地缓存时长（设为 0 禁用缓存）。</li>
 *   <li>{@code journalDir}：数据库不可用时结算记录的本地落盘目录，恢复后自动补录。</li>
 * </ul>
 */
@ConfigurationProperties(prefix = "gateway.billing")
public record BillingProperties(
        boolean asyncSettle,
        int batchSize,
        Duration flushInterval,
        int queueCapacity,
        Duration accountCacheTtl,
        String journalDir
) {
    public BillingProperties {
        batchSize = Math.clamp(batchSize <= 0 ? 256 : batchSize, 1, 2000);
        flushInterval = flushInterval == null || flushInterval.isNegative() || flushInterval.isZero()
                ? Duration.ofMillis(100) : flushInterval;
        queueCapacity = Math.clamp(queueCapacity <= 0 ? 50_000 : queueCapacity, 100, 500_000);
        accountCacheTtl = accountCacheTtl == null || accountCacheTtl.isNegative()
                ? Duration.ofSeconds(1) : accountCacheTtl;
        journalDir = journalDir == null || journalDir.isBlank() ? "data/billing-journal" : journalDir;
    }

    public static BillingProperties defaults() {
        return new BillingProperties(true, 256, Duration.ofMillis(100), 50_000, Duration.ofSeconds(1), null);
    }

    public static BillingProperties syncDefaults() {
        return new BillingProperties(false, 256, Duration.ofMillis(100), 50_000, Duration.ZERO, null);
    }
}
