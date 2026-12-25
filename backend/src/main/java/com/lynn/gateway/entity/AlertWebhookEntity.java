package com.lynn.gateway.entity;

import com.lynn.gateway.security.EncryptedProxyUrlConverter;
import com.lynn.gateway.security.EncryptedStringConverter;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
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

/** 告警通知 Webhook 持久化实体，签名密钥使用 AES-GCM 加密落库。 */
@Entity
@Table(name = "alert_webhooks")
public class AlertWebhookEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String name;
    private String provider;
    /** 地址本身就是凭据，加密落库；转换器兼容升级前写入的明文地址。 */
    @Convert(converter = EncryptedProxyUrlConverter.class)
    private String url;
    @Convert(converter = EncryptedStringConverter.class)
    private String secret;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "events")
    private List<String> events = new ArrayList<>();
    private BigDecimal lowBalanceThreshold = new BigDecimal("5.000000");
    private int cooldownSeconds = 300;
    private boolean enabled = true;
    private OffsetDateTime lastTriggeredAt;
    private Integer lastStatus;
    private String lastError;
    @Column(insertable = false, updatable = false)
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt = OffsetDateTime.now();

    protected AlertWebhookEntity() {}

    public AlertWebhookEntity(String name, String provider, String url, String secret, Collection<String> events,
                              BigDecimal lowBalanceThreshold, int cooldownSeconds, boolean enabled) {
        this.name = name;
        this.provider = provider;
        this.url = url;
        this.secret = secret;
        this.events = events == null ? new ArrayList<>() : new ArrayList<>(events);
        this.lowBalanceThreshold = lowBalanceThreshold == null ? new BigDecimal("5.000000") : lowBalanceThreshold;
        this.cooldownSeconds = Math.max(0, cooldownSeconds);
        this.enabled = enabled;
        this.updatedAt = OffsetDateTime.now();
    }

    public Long getId() { return id; }
    public String getName() { return name; }
    public String getProvider() { return provider; }
    public String getUrl() { return url; }
    public String getSecret() { return secret; }
    public List<String> getEvents() { return events == null ? List.of() : List.copyOf(events); }
    public BigDecimal getLowBalanceThreshold() { return lowBalanceThreshold; }
    public int getCooldownSeconds() { return cooldownSeconds; }
    public boolean isEnabled() { return enabled; }
    public OffsetDateTime getLastTriggeredAt() { return lastTriggeredAt; }
    public Integer getLastStatus() { return lastStatus; }
    public String getLastError() { return lastError; }
    public OffsetDateTime getCreatedAt() { return createdAt; }

    public void update(String name, String provider, String url, String newSecret, boolean clearSecret,
                       Collection<String> events, BigDecimal lowBalanceThreshold, int cooldownSeconds, boolean enabled) {
        this.name = name;
        this.provider = provider;
        this.url = url;
        if (clearSecret) {
            this.secret = null;
        } else if (newSecret != null && !newSecret.isBlank()) {
            this.secret = newSecret.trim();
        }
        this.events = events == null ? new ArrayList<>() : new ArrayList<>(events);
        this.lowBalanceThreshold = lowBalanceThreshold == null ? new BigDecimal("5.000000") : lowBalanceThreshold;
        this.cooldownSeconds = Math.max(0, cooldownSeconds);
        this.enabled = enabled;
        this.updatedAt = OffsetDateTime.now();
    }

    public void recordDelivery(OffsetDateTime triggeredAt, Integer status, String error) {
        this.lastTriggeredAt = triggeredAt;
        this.lastStatus = status;
        this.lastError = error;
        this.updatedAt = triggeredAt;
    }
}
