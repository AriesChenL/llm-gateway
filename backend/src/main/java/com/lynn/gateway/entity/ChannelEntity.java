package com.lynn.gateway.entity;

import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.domain.ChannelSummary;
import com.lynn.gateway.security.EncryptedStringConverter;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.List;
import java.util.Map;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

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
    /** 对外的模型名。 */
    @JdbcTypeCode(SqlTypes.ARRAY)
    private List<String> models;
    /** 对外模型名到上游模型名的映射。 */
    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, String> modelMap;
    private int priority;
    private int weight;
    private boolean enabled;

    protected ChannelEntity() {}

    public ChannelEntity(String upstreamKey) {
        this.apiKey = upstreamKey;
    }

    public Long getId() { return id; }

    public void configure(String name, String protocol, String baseUrl, List<String> models,
                          Map<String, String> modelMap, int priority, int weight, boolean enabled) {
        this.name = name;
        this.protocol = protocol;
        this.baseUrl = baseUrl;
        this.models = models;
        this.modelMap = modelMap;
        this.priority = priority;
        this.weight = weight;
        this.enabled = enabled;
    }

    public void replaceKey(String upstreamKey) { this.apiKey = upstreamKey; }

    /** 路由用的视图，带解密后的上游 Key；不会返回给调用方或管理员。 */
    public Channel toChannel() {
        return new Channel(id, name, protocol, baseUrl, apiKey, Map.copyOf(modelMap), priority, weight);
    }

    public ChannelSummary toSummary() {
        return new ChannelSummary(id, name, protocol, baseUrl, List.copyOf(models), Map.copyOf(modelMap),
                priority, weight, enabled);
    }
}
