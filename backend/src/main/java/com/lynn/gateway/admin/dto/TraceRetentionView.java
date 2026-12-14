package com.lynn.gateway.admin.dto;

import java.time.OffsetDateTime;

/** Trace 留存策略与当前存储占用概览。 */
public record TraceRetentionView(
        Integer previewRetentionDays,
        Integer logRetentionDays,
        boolean autoCleanupEnabled,
        OffsetDateTime lastCleanupAt,
        long lastPreviewsCleared,
        long lastLogsDeleted,
        long totalLogs,
        long logsWithPreview,
        OffsetDateTime oldestLogAt) {}
