package com.lynn.gateway.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 一次转发请求的 trace；存库之前 {@code createdAt} 为 null。
 *
 * @param model          统一的对外模型名，计费和统计都按它
 * @param requestedModel 调用方实际发来的名字，用了别名时和 model 不同，否则为 null
 */
public record RequestLog(UUID traceId, OffsetDateTime createdAt, long userId, long apiKeyId, String protocol,
                         String model, String requestedModel, boolean stream, Long channelId, String upstreamModel, Integer statusCode,
                         String error, List<Attempt> attempts, Integer ttftMs, int durationMs,
                         long inputTokens, long outputTokens, long cacheReadTokens, long cacheWriteTokens,
                         BigDecimal cost) {}
