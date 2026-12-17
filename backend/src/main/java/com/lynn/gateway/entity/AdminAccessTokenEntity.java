package com.lynn.gateway.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 给外部 Agent / CLI 签发的受控管理访问令牌实体（仅存 SHA-256 哈希，不落明文）。 */
@Entity
@Table(name = "admin_access_tokens")
public class AdminAccessTokenEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String name;

    @Column(name = "token_hash", nullable = false, unique = true)
    private String tokenHash;

    @Column(name = "token_prefix", nullable = false)
    private String tokenPrefix;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private List<String> scopes = new ArrayList<>();

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(name = "expires_at")
    private OffsetDateTime expiresAt;

    @Column(name = "last_used_at")
    private OffsetDateTime lastUsedAt;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt = OffsetDateTime.now(ZoneOffset.UTC);

    protected AdminAccessTokenEntity() {}

    public AdminAccessTokenEntity(String name, String tokenHash, String tokenPrefix,
                                  Collection<String> scopes, OffsetDateTime expiresAt) {
        this.name = name;
        this.tokenHash = tokenHash;
        this.tokenPrefix = tokenPrefix;
        this.scopes = new ArrayList<>(scopes);
        this.enabled = true;
        this.expiresAt = expiresAt;
        this.createdAt = OffsetDateTime.now(ZoneOffset.UTC);
    }

    public void update(String name, Collection<String> scopes, boolean enabled, OffsetDateTime expiresAt) {
        this.name = name;
        this.scopes = new ArrayList<>(scopes);
        this.enabled = enabled;
        this.expiresAt = expiresAt;
    }

    public Long getId() { return id; }
    public String getName() { return name; }
    public String getTokenHash() { return tokenHash; }
    public String getTokenPrefix() { return tokenPrefix; }
    public List<String> getScopes() { return scopes == null ? List.of() : List.copyOf(scopes); }
    public boolean isEnabled() { return enabled; }
    public OffsetDateTime getExpiresAt() { return expiresAt; }
    public OffsetDateTime getLastUsedAt() { return lastUsedAt; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
}
