package com.lynn.gateway.admin;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Trace 列表的筛选条件，字段为 null 表示不筛选。
 *
 * @param status     ok、error 或具体状态码
 * @param prefixHash 稳定会话前缀的 12 位 SHA-256 指纹
 * @param clientApp  客户端/工具来源（如 Claude Code / Codex / Playground）
 * @param sessionId  自定义 Header 归类的 Session ID
 * @param from       时间段起点（含）
 * @param to         时间段终点（不含）
 */
public record LogFilter(UUID traceId, Long userId, Long apiKeyId, Long channelId, String model, String status,
                        String prefixHash, String clientApp, String sessionId, OffsetDateTime from, OffsetDateTime to) {

    public LogFilter(UUID traceId, Long userId, Long apiKeyId, Long channelId, String model, String status,
                     String prefixHash, String clientApp, OffsetDateTime from, OffsetDateTime to) {
        this(traceId, userId, apiKeyId, channelId, model, status, prefixHash, clientApp, null, from, to);
    }
}
