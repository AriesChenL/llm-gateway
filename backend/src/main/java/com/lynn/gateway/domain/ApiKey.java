package com.lynn.gateway.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 从调用方请求里解析出的有效 API Key 及其细粒度治理策略。
 *
 * @param rpmLimit            每分钟最多请求数，null 表示不限
 * @param tpmLimit            每分钟最多 Token 数（输入+输出+缓存），null 表示不限
 * @param budgetUsd           周期预算上限（美元），null 表示不限
 * @param budgetPeriod        预算统计周期（daily / weekly / monthly / total）
 * @param budgetFallbackModel 预算耗尽时自动降级到的对外模型名，null 表示超限直接返回 402
 * @param allowedModels       允许访问的对外模型白名单，空列表表示不限制
 * @param expiresAt           过期时间，null 表示永不过期
 */
public record ApiKey(
        long id,
        long userId,
        Integer rpmLimit,
        Integer tpmLimit,
        BigDecimal budgetUsd,
        BudgetPeriod budgetPeriod,
        String budgetFallbackModel,
        List<String> allowedModels,
        OffsetDateTime expiresAt) {

    public ApiKey {
        allowedModels = allowedModels == null ? List.of() : List.copyOf(allowedModels);
    }

    public ApiKey(long id, long userId, Integer rpmLimit) {
        this(id, userId, rpmLimit, null, null, null, null, List.of(), null);
    }

    public boolean isExpired(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt.toInstant());
    }

    /** 白名单为空时允许全部模型；非空时仅允许列表内的对外模型。 */
    public boolean isModelAllowed(String canonicalModel) {
        return allowedModels.isEmpty() || allowedModels.contains(canonicalModel);
    }

    public boolean hasBudget() {
        return budgetUsd != null && budgetUsd.signum() > 0;
    }

    public BudgetPeriod effectiveBudgetPeriod() {
        return budgetPeriod == null ? BudgetPeriod.MONTHLY : budgetPeriod;
    }
}
