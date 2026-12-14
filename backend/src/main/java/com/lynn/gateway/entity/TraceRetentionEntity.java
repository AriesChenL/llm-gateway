package com.lynn.gateway.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;

/** Trace 日志两级自动留存与清理配置（单例行，固定主键 id = 1）。 */
@Entity
@Table(name = "trace_retention_settings")
public class TraceRetentionEntity {
    public static final short ID = 1;

    @Id
    private short id = ID;
    /** 请求快照（request_preview）保留天数；null 表示永久保留。 */
    private Integer previewRetentionDays;
    /** 完整 Trace 记录保留天数；null 表示永久保留。 */
    private Integer logRetentionDays;
    private boolean autoCleanupEnabled = true;
    private OffsetDateTime lastCleanupAt;
    private long lastPreviewsCleared;
    private long lastLogsDeleted;
    private OffsetDateTime updatedAt = OffsetDateTime.now();

    protected TraceRetentionEntity() {}

    public static TraceRetentionEntity defaults() {
        TraceRetentionEntity e = new TraceRetentionEntity();
        e.id = ID;
        e.previewRetentionDays = 7;
        e.logRetentionDays = 90;
        e.autoCleanupEnabled = true;
        e.updatedAt = OffsetDateTime.now();
        return e;
    }

    public short getId() { return id; }
    public Integer getPreviewRetentionDays() { return previewRetentionDays; }
    public Integer getLogRetentionDays() { return logRetentionDays; }
    public boolean isAutoCleanupEnabled() { return autoCleanupEnabled; }
    public OffsetDateTime getLastCleanupAt() { return lastCleanupAt; }
    public long getLastPreviewsCleared() { return lastPreviewsCleared; }
    public long getLastLogsDeleted() { return lastLogsDeleted; }

    public void updatePolicy(Integer previewRetentionDays, Integer logRetentionDays, boolean autoCleanupEnabled) {
        this.previewRetentionDays = previewRetentionDays;
        this.logRetentionDays = logRetentionDays;
        this.autoCleanupEnabled = autoCleanupEnabled;
        this.updatedAt = OffsetDateTime.now();
    }

    public void recordCleanup(OffsetDateTime executedAt, long previewsCleared, long logsDeleted) {
        this.lastCleanupAt = executedAt;
        this.lastPreviewsCleared = previewsCleared;
        this.lastLogsDeleted = logsDeleted;
        this.updatedAt = executedAt;
    }
}
