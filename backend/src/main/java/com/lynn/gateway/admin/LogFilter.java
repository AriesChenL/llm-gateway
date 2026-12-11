package com.lynn.gateway.admin;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Trace 列表的筛选条件，字段为 null 表示不筛选。
 *
 * @param status ok、error 或具体状态码
 * @param from   时间段起点（含）
 * @param to     时间段终点（不含）
 * @param before 翻页用：只取这个时间之前的记录
 */
public record LogFilter(UUID traceId, Long userId, Long apiKeyId, Long channelId, String model, String status,
                        OffsetDateTime from, OffsetDateTime to, OffsetDateTime before) {}
