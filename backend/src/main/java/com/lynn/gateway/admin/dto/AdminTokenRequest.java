package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.NotBlank;
import java.time.OffsetDateTime;
import java.util.List;

/** 创建或更新给外部 Agent / CLI 使用的管理访问令牌。 */
public record AdminTokenRequest(
        @NotBlank String name,
        List<String> scopes,
        Boolean enabled,
        OffsetDateTime expiresAt) {}
