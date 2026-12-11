package com.lynn.gateway.domain;

import java.time.OffsetDateTime;

/** 给管理员看的 API Key：只有前缀，不含 Key 本身和哈希。{@code rpmLimit} 为 null 表示不限。 */
public record ApiKeySummary(long id, String name, String keyPrefix, boolean enabled, Integer rpmLimit,
                            OffsetDateTime createdAt) {}
