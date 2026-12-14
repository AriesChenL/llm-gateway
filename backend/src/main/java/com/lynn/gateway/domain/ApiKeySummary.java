package com.lynn.gateway.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/** 给管理员看的 API Key：只有前缀，不含 Key 本身和哈希。 */
public record ApiKeySummary(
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
        OffsetDateTime createdAt) {}
