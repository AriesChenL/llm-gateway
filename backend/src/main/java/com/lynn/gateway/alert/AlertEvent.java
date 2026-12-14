package com.lynn.gateway.alert;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条待异步投递的网关告警事件。
 *
 * @param type       事件类型
 * @param targetKey  防刷屏冷却去重键（例如 {@code channel:1}、{@code key:5}、{@code user:2}）
 * @param title      告警标题
 * @param summary    告警摘要说明
 * @param fields     结构化键值对明细（用于飞书卡片 / Slack / 企微展示）
 * @param occurredAt 事件发生时间
 */
public record AlertEvent(
        AlertEventType type,
        String targetKey,
        String title,
        String summary,
        Map<String, String> fields,
        Instant occurredAt) {

    public AlertEvent {
        fields = fields == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        occurredAt = occurredAt == null ? Instant.now() : occurredAt;
    }
}
