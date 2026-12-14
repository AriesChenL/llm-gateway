package com.lynn.gateway.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/** API Key 页的一行：Key 治理策略、所属用户、最近使用时间、近 24 小时用量与当前预算周期已用费用。 */
public record ApiKeyOverview(
        long id,
        String name,
        String keyPrefix,
        boolean enabled,
        Integer rpmLimit,
        Integer tpmLimit,
        BigDecimal budgetUsd,
        String budgetPeriod,
        String budgetFallbackModel,
        List<String> allowedModels,
        OffsetDateTime expiresAt,
        OffsetDateTime createdAt,
        long userId,
        String userName,
        OffsetDateTime lastUsedAt,
        long requests24h,
        BigDecimal cost24h,
        BigDecimal periodCost) {}
