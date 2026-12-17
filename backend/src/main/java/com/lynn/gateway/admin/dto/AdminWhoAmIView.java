package com.lynn.gateway.admin.dto;

import java.time.OffsetDateTime;
import java.util.List;

/** {@code GET /admin/auth/whoami} 返回的当前管理端身份与权限信息。 */
public record AdminWhoAmIView(
        boolean master,
        Long tokenId,
        String name,
        List<String> scopes,
        OffsetDateTime expiresAt) {}
