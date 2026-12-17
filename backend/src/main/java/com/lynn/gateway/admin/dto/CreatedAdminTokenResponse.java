package com.lynn.gateway.admin.dto;

import java.time.OffsetDateTime;
import java.util.List;

/** 签发管理访问令牌时一次性返回的明文响应（之后无法再查看）。 */
public record CreatedAdminTokenResponse(
        long id,
        String token,
        String tokenPrefix,
        String name,
        List<String> scopes,
        OffsetDateTime expiresAt) {}
