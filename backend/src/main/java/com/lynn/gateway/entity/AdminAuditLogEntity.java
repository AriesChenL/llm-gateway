package com.lynn.gateway.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 管理员后台操作审计记录实体（敏感字段在写入前已完成脱敏）。 */
@Entity
@Table(name = "admin_audit_logs")
public class AdminAuditLogEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(nullable = false)
    private String action;

    @Column(name = "resource_type", nullable = false)
    private String resourceType;

    @Column(name = "resource_id")
    private String resourceId;

    @Column(nullable = false)
    private String summary;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "before_state", columnDefinition = "jsonb")
    private String beforeState;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "after_state", columnDefinition = "jsonb")
    private String afterState;

    @Column(name = "actor_ip")
    private String actorIp;

    @Column(name = "actor_name")
    private String actorName;

    protected AdminAuditLogEntity() {}

    public AdminAuditLogEntity(String action, String resourceType, String resourceId,
                               String summary, String beforeState, String afterState, String actorIp) {
        this(action, resourceType, resourceId, summary, beforeState, afterState, actorIp, null);
    }

    public AdminAuditLogEntity(String action, String resourceType, String resourceId,
                               String summary, String beforeState, String afterState,
                               String actorIp, String actorName) {
        this.createdAt = OffsetDateTime.now(ZoneOffset.UTC);
        this.action = action;
        this.resourceType = resourceType;
        this.resourceId = resourceId;
        this.summary = summary;
        this.beforeState = beforeState;
        this.afterState = afterState;
        this.actorIp = actorIp;
        this.actorName = actorName;
    }

    public Long getId() { return id; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public String getAction() { return action; }
    public String getResourceType() { return resourceType; }
    public String getResourceId() { return resourceId; }
    public String getSummary() { return summary; }
    public String getBeforeState() { return beforeState; }
    public String getAfterState() { return afterState; }
    public String getActorIp() { return actorIp; }
    public String getActorName() { return actorName; }
}
