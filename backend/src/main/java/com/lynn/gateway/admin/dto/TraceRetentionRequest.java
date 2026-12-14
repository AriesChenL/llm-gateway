package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * 更新 Trace 两级自动留存与清理策略。
 *
 * @param previewRetentionDays 请求体快照（request_preview）保留天数，null 表示永久保留
 * @param logRetentionDays     完整 Trace 记录保留天数，null 表示永久保留
 * @param autoCleanupEnabled   是否开启后台定时自动清理（每小时检查一次）
 */
public record TraceRetentionRequest(
        @Min(1) @Max(3650) Integer previewRetentionDays,
        @Min(1) @Max(3650) Integer logRetentionDays,
        boolean autoCleanupEnabled) {}
