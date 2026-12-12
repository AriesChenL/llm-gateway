package com.lynn.gateway.admin.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * 管理端 Playground（模型调试台）响应与流式 SSE 事件 DTO 集合。
 */
public final class PlaygroundChatResult {

    private PlaygroundChatResult() {}

    /** 实际按选定入口协议构造的脱敏请求快照。 */
    public record RequestInfo(
            String method,
            String path,
            Map<String, String> headers,
            JsonNode body) {}

    /** 流式模式下捕获的单帧原始 SSE 事件。 */
    public record SseEvent(
            int index,
            long elapsedMs,
            String event,
            String data) {}

    /** 标准入口格式响应快照（流式时同时附带合并后 JSON 与完整原始 SSE 帧列表）。 */
    public record ResponseInfo(
            int status,
            Map<String, String> headers,
            JsonNode body,
            List<SseEvent> rawSseEvents) {}

    /** 单次渠道路由尝试记录。 */
    public record AttemptInfo(
            long channelId,
            String channelName,
            String protocol,
            String upstreamModel,
            int status,
            long latencyMs,
            String error) {}

    /** 路由渠道与容灾汇总。 */
    public record RoutingInfo(
            Long channelId,
            String channelName,
            String upstreamProtocol,
            String upstreamModel,
            boolean proxyUsed,
            int failoverCount,
            List<AttemptInfo> attempts) {}

    /** 首字耗时与总耗时（毫秒）。 */
    public record TimingInfo(
            Integer ttftMs,
            long totalMs) {}

    /**
     * 统一口径 Token 用量与 Prompt Caching 命中明细：
     * {@code totalInputTokens = uncachedInputTokens + cacheReadTokens + cacheCreationTokens}，
     * 且 {@code inputTokens == uncachedInputTokens}，保证比例条总和为 100% 且
     * {@code cacheHitRate = totalInputTokens > 0 ? cacheReadTokens / totalInputTokens : 0}。
     */
    public record UsageInfo(
            long inputTokens,
            long outputTokens,
            long cacheReadTokens,
            long cacheCreationTokens,
            long reasoningTokens,
            long uncachedInputTokens,
            long totalInputTokens,
            double cacheHitRate,
            BigDecimal costUsd) {}

    /** 提取后的助手回复文本、思考过程与结束原因。 */
    public record AssistantInfo(
            String content,
            String reasoningContent,
            String finishReason) {}

    /** SSE {@code event: meta}：请求发出瞬间推送 traceId 与完整入口请求快照。 */
    public record MetaEvent(
            String traceId,
            RequestInfo request) {}

    /** SSE {@code event: chunk}：每收到一帧上游分片实时推送增量文本/思考与原始 SSE 帧。 */
    public record ChunkEvent(
            String textDelta,
            String reasoningDelta,
            SseEvent sseEvent) {}

    /** SSE {@code event: done} 与非流式成功响应的统一完整观测体。 */
    public record DoneResult(
            String traceId,
            boolean traceStored,
            RequestInfo request,
            ResponseInfo response,
            RoutingInfo routing,
            TimingInfo timing,
            UsageInfo usage,
            AssistantInfo assistant) {}

    /** SSE {@code event: error} 与非流式失败响应的统一结构化错误观测体。 */
    public record ErrorResult(
            boolean error,
            int status,
            String errorType,
            String message,
            String rawError,
            String traceId,
            boolean traceStored,
            RequestInfo request,
            ResponseInfo response,
            RoutingInfo routing,
            TimingInfo timing) {}
}
