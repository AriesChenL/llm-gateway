package com.lynn.gateway.entity;

import com.lynn.gateway.domain.Attempt;
import com.lynn.gateway.domain.RequestLog;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

/**
 * 只追加不修改的 trace 记录。主键由网关生成，所以用 {@link #isNew()} 告诉 Spring Data 直接 insert，
 * 不必先查一次；记录保存或加载之后变为 false，否则删除会被 Spring Data 静默跳过。
 */
@Entity
@Table(name = "request_logs")
public class RequestLogEntity implements Persistable<UUID> {
    @Id
    private UUID traceId;
    @Column(insertable = false, updatable = false)
    private OffsetDateTime createdAt;
    private long userId;
    private long apiKeyId;
    private String protocol;
    private String model;
    private String requestedModel;
    private boolean stream;
    private Long channelId;
    private String upstreamModel;
    private Integer statusCode;
    private String error;
    @JdbcTypeCode(SqlTypes.JSON)
    private List<Attempt> attempts;
    private Integer ttftMs;
    private int durationMs;
    private long inputTokens;
    private long outputTokens;
    private long cacheReadTokens;
    private long cacheWriteTokens;
    private BigDecimal cost;
    private String systemHash;
    private String prefixHash;
    private Integer messageCount;
    private String requestPreview;
    private String fallbackFromModel;
    private String fallbackReason;
    private String clientApp;
    private String sessionId;
    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, String> customHeaders;
    private String responsePreview;
    private boolean usageEstimated;
    @Transient
    private boolean isNew = true;

    protected RequestLogEntity() {}

    public static RequestLogEntity of(RequestLog l) {
        RequestLogEntity e = new RequestLogEntity();
        e.traceId = l.traceId();
        e.userId = l.userId();
        e.apiKeyId = l.apiKeyId();
        e.protocol = l.protocol();
        e.model = l.model();
        e.requestedModel = l.requestedModel();
        e.stream = l.stream();
        e.channelId = l.channelId();
        e.upstreamModel = l.upstreamModel();
        e.statusCode = l.statusCode();
        e.error = l.error();
        e.attempts = l.attempts();
        e.ttftMs = l.ttftMs();
        e.durationMs = l.durationMs();
        e.inputTokens = l.inputTokens();
        e.outputTokens = l.outputTokens();
        e.cacheReadTokens = l.cacheReadTokens();
        e.cacheWriteTokens = l.cacheWriteTokens();
        e.cost = l.cost();
        e.systemHash = l.systemHash();
        e.prefixHash = l.prefixHash();
        e.messageCount = l.messageCount();
        e.requestPreview = l.requestPreview();
        e.fallbackFromModel = l.fallbackFromModel();
        e.fallbackReason = l.fallbackReason();
        e.clientApp = l.clientApp();
        e.sessionId = l.sessionId();
        e.customHeaders = l.customHeaders() == null || l.customHeaders().isEmpty() ? null : Map.copyOf(l.customHeaders());
        e.responsePreview = l.responsePreview();
        e.usageEstimated = l.usageEstimated();
        return e;
    }

    public RequestLog toLog() {
        return new RequestLog(traceId, createdAt, userId, apiKeyId, protocol, model, requestedModel, stream, channelId, upstreamModel,
                statusCode, error, attempts, ttftMs, durationMs, inputTokens, outputTokens, cacheReadTokens,
                cacheWriteTokens, cost, systemHash, prefixHash, messageCount, requestPreview,
                fallbackFromModel, fallbackReason, clientApp, sessionId, customHeaders, responsePreview, usageEstimated);
    }

    @Override
    public UUID getId() { return traceId; }

    @Override
    public boolean isNew() { return isNew; }

    @PostLoad
    @PostPersist
    void markStored() { isNew = false; }
}
