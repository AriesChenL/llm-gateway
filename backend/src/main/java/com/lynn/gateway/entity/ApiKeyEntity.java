package com.lynn.gateway.entity;

import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.domain.ApiKeySummary;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;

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

    public ApiKey toApiKey() {
        return new ApiKey(id, userId, rpmLimit);
    }

    public ApiKeySummary toSummary() {
        return new ApiKeySummary(id, name, keyPrefix, enabled, rpmLimit, createdAt);
    }
}
