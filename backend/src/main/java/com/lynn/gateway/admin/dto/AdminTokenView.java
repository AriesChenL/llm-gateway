package com.lynn.gateway.admin.dto;

import java.time.OffsetDateTime;
import java.util.List;

/** 列表展示用的脱敏管理令牌视图（绝不包含明文与哈希）。 */
public record AdminTokenView(
        long id,
        String name,
        String tokenPrefix,
        List<String> scopes,
        boolean enabled,
        OffsetDateTime expiresAt,
        OffsetDateTime lastUsedAt,
        OffsetDateTime createdAt) {}
