package com.lynn.gateway.security;

import java.time.OffsetDateTime;
import java.util.Set;

/** 已通过 {@link AdminAuthInterceptor} 鉴权的管理端调用主体（超级 Token 或受控 CLI/Agent 令牌）。 */
public record AdminPrincipal(
        boolean master,
        Long tokenId,
        String name,
        Set<String> scopes,
        OffsetDateTime expiresAt) {

    public static final AdminPrincipal MASTER = new AdminPrincipal(
            true, null, "master", Set.of(AdminScope.ADMIN), null);

    /** 写入审计日志的操作者标识。 */
    public String actorLabel() {
        return master ? "master" : "cli:" + name;
    }
}
