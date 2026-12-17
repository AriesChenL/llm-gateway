package com.lynn.gateway.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** 按自定义 Session ID 聚合的会话摘要（供 ReAct Agent 会话列表与回溯页头展示）。 */
public record SessionSummary(
        String sessionId,
        long turns,
        long errors,
        long fallbackCount,
        long userId,
        long apiKeyId,
        String clientApp,
        List<String> models,
        Map<String, String> customHeaders,
        OffsetDateTime firstAt,
        OffsetDateTime lastAt,
        long totalDurationMs,
        long inputTokens,
        long outputTokens,
        long cacheReadTokens,
        long cacheWriteTokens,
        BigDecimal cacheHitRate,
        BigDecimal totalCost) {}
