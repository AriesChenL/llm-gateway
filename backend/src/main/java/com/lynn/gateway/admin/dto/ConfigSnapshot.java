package com.lynn.gateway.admin.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.domain.PricingRules;
import com.lynn.gateway.domain.TraceHeaderSettings;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 网关脱敏配置快照（供备份、审计与跨环境迁移使用；绝不包含上游明文 apiKey、代理密码或 Webhook 签名密钥）。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ConfigSnapshot(
        int schemaVersion,
        OffsetDateTime exportedAt,
        List<ModelEntry> models,
        BreakerSettingsBody breakerSettings,
        List<BreakerRuleEntry> breakerRules,
        List<ChannelEntry> channels,
        List<AlertWebhookEntry> alertWebhooks,
        TraceRetentionEntry traceRetention,
        TraceHeaderSettings traceHeaderSettings
) {
    public ConfigSnapshot(int schemaVersion, OffsetDateTime exportedAt, List<ModelEntry> models,
                          BreakerSettingsBody breakerSettings, List<BreakerRuleEntry> breakerRules,
                          List<ChannelEntry> channels, List<AlertWebhookEntry> alertWebhooks,
                          TraceRetentionEntry traceRetention) {
        this(schemaVersion, exportedAt, models, breakerSettings, breakerRules,
                channels, alertWebhooks, traceRetention, null);
    }

    public static final int CURRENT_VERSION = 1;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ModelEntry(
            String name,
            BigDecimal inputPrice,
            BigDecimal outputPrice,
            BigDecimal cacheReadPrice,
            BigDecimal cacheWritePrice,
            PricingRules pricingRules,
            List<String> aliases,
            List<String> fallbackModels,
            FallbackPolicyEntry fallbackPolicy
    ) {
        public ModelEntry(String name, BigDecimal inputPrice, BigDecimal outputPrice,
                          BigDecimal cacheReadPrice, BigDecimal cacheWritePrice,
                          PricingRules pricingRules, List<String> aliases, List<String> fallbackModels) {
            this(name, inputPrice, outputPrice, cacheReadPrice, cacheWritePrice,
                    pricingRules, aliases, fallbackModels, null);
        }
    }

    /** 跨环境可移植的自定义降级路径快照（用 channelName 代替环境相关的数字 channelId）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FallbackPolicyEntry(
            boolean enabled,
            FallbackPolicy.FallbackTriggers defaultTriggers,
            List<FallbackStepEntry> steps,
            Boolean sanitizeOnFallback
    ) {
        public FallbackPolicyEntry(boolean enabled, FallbackPolicy.FallbackTriggers defaultTriggers,
                                   List<FallbackStepEntry> steps) {
            this(enabled, defaultTriggers, steps, Boolean.TRUE);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FallbackStepEntry(
            String model,
            String channelName,
            boolean ignoreBreaker,
            FallbackPolicy.FallbackTriggers triggers
    ) {}

    public record BreakerRuleEntry(
            String name,
            Set<Integer> statusCodes,
            String keyword,
            long openSeconds,
            boolean enabled
    ) {}

    public record ChannelEntry(
            String name,
            String protocol,
            String baseUrl,
            Map<String, String> deployments,
            int priority,
            int weight,
            BigDecimal priceMultiplier,
            boolean enabled
    ) {
        public ChannelEntry {
            priceMultiplier = priceMultiplier == null ? BigDecimal.ONE : priceMultiplier;
        }
    }

    public record AlertWebhookEntry(
            String name,
            String provider,
            String url,
            List<String> events,
            BigDecimal lowBalanceThreshold,
            int cooldownSeconds,
            boolean enabled
    ) {}

    public record TraceRetentionEntry(
            Integer previewRetentionDays,
            Integer logRetentionDays,
            boolean autoCleanupEnabled
    ) {}
}
