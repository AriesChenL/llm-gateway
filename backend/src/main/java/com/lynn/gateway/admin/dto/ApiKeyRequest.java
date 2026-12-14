package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 新建或修改 API Key 及其细粒度治理策略。
 *
 * @param name                备注，比如这个 Key 用在哪台机器或工具上
 * @param rpmLimit            每分钟最多请求数，null 表示不限
 * @param enabled             修改时传 true / false 可以启用或停用；null 表示不变
 * @param tpmLimit            每分钟最多 Token 数，null 表示不限
 * @param budgetUsd           周期预算上限（美元），null 表示不限
 * @param budgetPeriod        预算统计周期（daily / weekly / monthly / total），有 budgetUsd 时默认 monthly
 * @param budgetFallbackModel 预算耗尽时自动降级到的对外模型名，null 表示超限直接返回 402
 * @param allowedModels       允许访问的对外模型白名单，null 或空列表表示不限制
 * @param expiresAt           过期时间，null 表示永不过期
 */
public record ApiKeyRequest(
        String name,
        @Positive Integer rpmLimit,
        Boolean enabled,
        @Positive Integer tpmLimit,
        @Positive BigDecimal budgetUsd,
        String budgetPeriod,
        String budgetFallbackModel,
        List<String> allowedModels,
        OffsetDateTime expiresAt) {}
