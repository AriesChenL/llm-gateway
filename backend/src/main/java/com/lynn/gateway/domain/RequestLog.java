package com.lynn.gateway.domain;

import com.lynn.gateway.common.TextSanitizer;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 一次转发请求的 trace；{@code createdAt} 为 null 时以写库时间为准。
 *
 * @param model             最终执行计费的统一对外模型名
 * @param requestedModel    调用方实际发来的名字，用了别名时和主模型不同，否则为 null
 * @param systemHash        System 提示词 12 位 SHA-256 指纹（排查 Prompt Cache 命中用）
 * @param prefixHash        稳定会话前缀（tools + system + 首条非 system 消息）12 位 SHA-256 指纹
 * @param messageCount      发往上游的消息总数（含 system / instructions 条目）
 * @param requestPreview    脱敏并截断后的发往上游请求 JSON 快照
 * @param responsePreview   脱敏并截断后的上游响应预览（含助手正文/思考/工具调用摘要）
 * @param fallbackFromModel 触发跨模型降级或预算降级时的原始主模型名；未降级为 null
 * @param fallbackReason    降级原因；未降级为 null
 * @param clientApp         调用方客户端/工具归类（如 Claude Code / Codex / Cursor / Playground）
 * @param sessionId         调用方通过自定义 Header 传入的会话归类标识（用于 ReAct Agent 多轮回溯）
 * @param usageEstimated    上游没给完整用量，Token 与费用按文本长度估算
 * @param customHeaders     按自定义前缀或白名单采集的扩展标签（绝不含鉴权等敏感头）
 */
public record RequestLog(UUID traceId, OffsetDateTime createdAt, long userId, long apiKeyId, String protocol,
                         String model, String requestedModel, boolean stream, Long channelId, String upstreamModel,
                         Integer statusCode, String error, List<Attempt> attempts, Integer ttftMs, int durationMs,
                         long inputTokens, long outputTokens, long cacheReadTokens, long cacheWriteTokens,
                         BigDecimal cost, String systemHash, String prefixHash, Integer messageCount,
                         String requestPreview, String fallbackFromModel, String fallbackReason, String clientApp,
                         String sessionId, Map<String, String> customHeaders, String responsePreview,
                         boolean usageEstimated) {

    public RequestLog {
        model = TextSanitizer.stripNul(model);
        requestedModel = TextSanitizer.stripNul(requestedModel);
        error = TextSanitizer.stripNul(error);
        requestPreview = TextSanitizer.stripNul(requestPreview);
        responsePreview = TextSanitizer.stripNul(responsePreview);
    }

    public RequestLog(UUID traceId, OffsetDateTime createdAt, long userId, long apiKeyId, String protocol,
                      String model, String requestedModel, boolean stream, Long channelId, String upstreamModel,
                      Integer statusCode, String error, List<Attempt> attempts, Integer ttftMs, int durationMs,
                      long inputTokens, long outputTokens, long cacheReadTokens, long cacheWriteTokens,
                      BigDecimal cost, String systemHash, String prefixHash, Integer messageCount,
                      String requestPreview, String fallbackFromModel, String fallbackReason, String clientApp) {
        this(traceId, createdAt, userId, apiKeyId, protocol, model, requestedModel, stream, channelId, upstreamModel,
                statusCode, error, attempts, ttftMs, durationMs, inputTokens, outputTokens, cacheReadTokens,
                cacheWriteTokens, cost, systemHash, prefixHash, messageCount, requestPreview,
                fallbackFromModel, fallbackReason, clientApp, null, null, null, false);
    }
}
