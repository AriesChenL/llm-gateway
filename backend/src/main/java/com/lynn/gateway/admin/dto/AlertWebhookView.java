package com.lynn.gateway.admin.dto;

import com.lynn.gateway.alert.WebhookUrls;
import com.lynn.gateway.entity.AlertWebhookEntity;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/** 告警 Webhook 列表视图（地址只展示到主机名，签名密钥仅返回 {@code hasSecret}）。 */
public record AlertWebhookView(
        long id,
        String name,
        String provider,
        String url,
        boolean hasSecret,
        List<String> events,
        BigDecimal lowBalanceThreshold,
        int cooldownSeconds,
        boolean enabled,
        OffsetDateTime lastTriggeredAt,
        Integer lastStatus,
        String lastError,
        OffsetDateTime createdAt) {

    public static AlertWebhookView of(AlertWebhookEntity e) {
        return new AlertWebhookView(
                e.getId(),
                e.getName(),
                e.getProvider(),
                WebhookUrls.mask(e.getUrl()),
                e.getSecret() != null && !e.getSecret().isBlank(),
                e.getEvents(),
                e.getLowBalanceThreshold(),
                e.getCooldownSeconds(),
                e.isEnabled(),
                e.getLastTriggeredAt(),
                e.getLastStatus(),
                e.getLastError(),
                e.getCreatedAt());
    }
}
