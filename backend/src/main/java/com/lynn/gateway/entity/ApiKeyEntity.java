package com.lynn.gateway.entity;

import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.domain.ApiKeySummary;
import com.lynn.gateway.domain.BudgetPeriod;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 只存 Key 的 SHA-256；{@code keyPrefix} 用于让管理员区分不同的 Key。 */
@Entity
@Table(name = "api_keys")
public class ApiKeyEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private long userId;
    private String keyHash;
    private String keyPrefix;
    private String name;
    private boolean enabled = true;
    /** 每分钟最多多少次请求，null 表示不限。 */
    private Integer rpmLimit;
    /** 每分钟最多多少 Token，null 表示不限。 */
    private Integer tpmLimit;
    /** 周期预算上限（美元），null 表示不限。 */
    private BigDecimal budgetUsd;
    /** 预算周期：daily / weekly / monthly / total。 */
    private String budgetPeriod;
    /** 预算超限时自动降级到的对外模型名，null 表示直接拦截 402。 */
    private String budgetFallbackModel;
    /** 允许访问的对外模型白名单，空列表表示不限制。 */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "allowed_models")
    private List<String> allowedModels = new ArrayList<>();
    /** 过期时间，null 表示永不过期。 */
    private OffsetDateTime expiresAt;
    @Column(insertable = false, updatable = false)
    private OffsetDateTime createdAt;

    protected ApiKeyEntity() {}

    public ApiKeyEntity(long userId, String keyHash, String keyPrefix, String name, Integer rpmLimit) {
        this.userId = userId;
        this.keyHash = keyHash;
        this.keyPrefix = keyPrefix;
        this.name = name;
        this.rpmLimit = rpmLimit;
    }

    public Long getId() { return id; }

    public long getUserId() { return userId; }

    public void disable() { this.enabled = false; }

    public void enable() { this.enabled = true; }

    public void configure(String name, Integer rpmLimit) {
        this.name = name;
        this.rpmLimit = rpmLimit;
    }

    public void configureGovernance(Integer tpmLimit, BigDecimal budgetUsd, BudgetPeriod budgetPeriod,
                                    String budgetFallbackModel, Collection<String> allowedModels,
                                    OffsetDateTime expiresAt) {
        this.tpmLimit = tpmLimit;
        this.budgetUsd = budgetUsd;
        this.budgetPeriod = budgetUsd == null ? null : (budgetPeriod == null ? BudgetPeriod.MONTHLY.code() : budgetPeriod.code());
        this.budgetFallbackModel = budgetUsd == null ? null : budgetFallbackModel;
        this.allowedModels = allowedModels == null ? new ArrayList<>() : new ArrayList<>(allowedModels);
        this.expiresAt = expiresAt;
    }

    public ApiKey toApiKey() {
        List<String> models = allowedModels == null ? List.of() : List.copyOf(allowedModels);
        return new ApiKey(id, userId, rpmLimit, tpmLimit, budgetUsd, BudgetPeriod.fromCode(budgetPeriod),
                budgetFallbackModel, models, expiresAt);
    }

    public ApiKeySummary toSummary() {
        List<String> models = allowedModels == null ? List.of() : List.copyOf(allowedModels);
        return new ApiKeySummary(id, name, keyPrefix, enabled, rpmLimit, tpmLimit, budgetUsd, budgetPeriod,
                budgetFallbackModel, models, expiresAt, createdAt);
    }
}
