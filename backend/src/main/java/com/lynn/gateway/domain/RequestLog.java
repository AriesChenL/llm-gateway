package com.lynn.gateway.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 一次转发请求的 trace；存库之前 {@code createdAt} 为 null。
 *
 * @param model             最终执行计费的统一对外模型名
 * @param requestedModel    调用方实际发来的名字，用了别名时和主模型不同，否则为 null
 * @param systemHash        System 提示词 12 位 SHA-256 指纹（排查 Prompt Cache 命中用）
 * @param prefixHash        稳定会话前缀（tools + system + 首条非 system 消息）12 位 SHA-256 指纹
 * @param messageCount      发往上游的消息总数（含 system / instructions 条目）
 * @param requestPreview    脱敏并截断后的发往上游请求 JSON 快照
 * @param fallbackFromModel 触发跨模型降级或预算降级时的原始主模型名；未降级为 null
 * @param fallbackReason    降级原因（{@code model_fallback} / {@code budget_fallback}）；未降级为 null
 * @param clientApp         调用方客户端/工具归类（如 Claude Code / Codex / Cursor / Playground）
 */
public record RequestLog(UUID traceId, OffsetDateTime createdAt, long userId, long apiKeyId, String protocol,
                         String model, String requestedModel, boolean stream, Long channelId, String upstreamModel, Integer statusCode,
                         String error, List<Attempt> attempts, Integer ttftMs, int durationMs,
                         long inputTokens, long outputTokens, long cacheReadTokens, long cacheWriteTokens,
                         BigDecimal cost, String systemHash, String prefixHash, Integer messageCount,
                         String requestPreview, String fallbackFromModel, String fallbackReason, String clientApp) {}
