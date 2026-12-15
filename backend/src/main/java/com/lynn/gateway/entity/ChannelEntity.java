package com.lynn.gateway.entity;

import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.domain.ChannelSummary;
import com.lynn.gateway.security.EncryptedProxyUrlConverter;
import com.lynn.gateway.security.EncryptedStringConverter;
import com.lynn.gateway.upstream.ProxyConfig;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapKeyColumn;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.Map;
import java.util.TreeMap;

@Entity
@Table(name = "channels")
public class ChannelEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String name;
    private String protocol;
    private String baseUrl;
    @Convert(converter = EncryptedStringConverter.class)
    private String apiKey;
    @Column(name = "proxy_url")
    @Convert(converter = EncryptedProxyUrlConverter.class)
    private String proxyUrl;
    /** 这个渠道提供的对外模型 → 它在该渠道上游的名字（存在 channel_models 表）。 */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "channel_models", joinColumns = @JoinColumn(name = "channel_id"))
    @MapKeyColumn(name = "model")
    @Column(name = "upstream_model")
    private final Map<String, String> deployments = new TreeMap<>();
    private int priority;
    private int weight;
    @Column(name = "price_multiplier", nullable = false)
    private BigDecimal priceMultiplier = BigDecimal.ONE;
    private boolean enabled;

    protected ChannelEntity() {}

    public ChannelEntity(String upstreamKey) {
        this.apiKey = upstreamKey;
    }

    public Long getId() { return id; }

    public String getName() { return name; }

    public String getProxyUrl() { return proxyUrl; }

    public boolean isEnabled() { return enabled; }

    public Map<String, String> getDeployments() { return Map.copyOf(deployments); }

    /** 兼容无代理配置签名（默认直连、1x 倍率）。 */
    public void configure(String name, String protocol, String baseUrl, Map<String, String> deployments,
                          int priority, int weight, boolean enabled) {
        configure(name, protocol, baseUrl, null, deployments, priority, weight, BigDecimal.ONE, enabled);
    }

    /** 兼容默认 1x 倍率配置签名。 */
    public void configure(String name, String protocol, String baseUrl, String proxyUrl,
                          Map<String, String> deployments, int priority, int weight, boolean enabled) {
        configure(name, protocol, baseUrl, proxyUrl, deployments, priority, weight, BigDecimal.ONE, enabled);
    }

    /** @param deployments 对外模型 → 上游模型名 */
    public void configure(String name, String protocol, String baseUrl, String proxyUrl,
                          Map<String, String> deployments, int priority, int weight,
                          BigDecimal priceMultiplier, boolean enabled) {
        this.name = name;
        this.protocol = protocol;
        this.baseUrl = baseUrl;
        this.proxyUrl = proxyUrl;
        this.deployments.clear();
        this.deployments.putAll(deployments);
        this.priority = priority;
        this.weight = weight;
        this.priceMultiplier = priceMultiplier == null ? BigDecimal.ONE : priceMultiplier;
        this.enabled = enabled;
    }

    public void replaceKey(String upstreamKey) { this.apiKey = upstreamKey; }

    public BigDecimal getPriceMultiplier() {
        return priceMultiplier == null ? BigDecimal.ONE : priceMultiplier;
    }

    /** 路由用的视图，带解密后的上游 Key 与代理 URL；不会返回给调用方或管理员。 */
    public Channel toChannel() {
        return new Channel(id, name, protocol, baseUrl, apiKey, proxyUrl,
                Map.copyOf(deployments), priority, weight, getPriceMultiplier());
    }

    public ChannelSummary toSummary() {
        return new ChannelSummary(id, name, protocol, baseUrl, ProxyConfig.mask(proxyUrl),
                new TreeMap<>(deployments), priority, weight, getPriceMultiplier(), enabled);
    }
}
