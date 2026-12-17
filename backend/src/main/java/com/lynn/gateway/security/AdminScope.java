package com.lynn.gateway.security;

import java.util.Locale;
import java.util.Set;

/**
 * 给外部 Agent / CLI 签发的管理访问令牌权限范围：
 * <ul>
 *   <li>{@code read}：只读观测与查询（Trace、Session 回溯、统计、容灾矩阵、模型/渠道/Key 列表、导出脱敏配置）</li>
 *   <li>{@code keys}：包含 {@code read} + 用户与业务 API Key 管理（创建用户/充值/签发与修改 API Key）</li>
 *   <li>{@code routing}：包含 {@code read} + 模型、自定义降级路径、渠道、熔断策略、告警、Session Header 与 Playground 调试</li>
 *   <li>{@code admin}：全权限管理（含配置导入、Trace 清理与管理令牌自身的签发/吊销）</li>
 * </ul>
 */
public final class AdminScope {
    public static final String READ = "read";
    public static final String KEYS = "keys";
    public static final String ROUTING = "routing";
    public static final String ADMIN = "admin";

    public static final Set<String> VALID = Set.of(READ, KEYS, ROUTING, ADMIN);

    private AdminScope() {}

    /** 判断指定路径与 HTTP 方法所需的最低权限范围。 */
    public static String requiredScope(String method, String path) {
        String m = method == null ? "GET" : method.toUpperCase(Locale.ROOT);
        String p = path == null ? "" : path;

        // 任何合法管理令牌都可自检当前身份与权限
        if (p.equals("/admin/auth/whoami")) {
            return READ;
        }
        // 管理访问令牌本身的增删改查仅限超级管理员或 admin scope
        if (p.startsWith("/admin/tokens")) {
            return ADMIN;
        }
        // 所有其余 GET 请求只需任意只读权限
        if ("GET".equals(m) || "HEAD".equals(m) || "OPTIONS".equals(m)) {
            return READ;
        }
        // 用户与业务 API Key 写操作
        if (p.startsWith("/admin/users") || p.startsWith("/admin/keys")) {
            return KEYS;
        }
        // 路由、模型、降级路径、渠道、熔断、告警、Session Header 与调试台写操作
        if (p.startsWith("/admin/models")
                || p.startsWith("/admin/channels")
                || p.startsWith("/admin/breaker")
                || p.startsWith("/admin/alerts")
                || p.startsWith("/admin/sessions/settings")
                || p.startsWith("/admin/playground")) {
            return ROUTING;
        }
        // 配置导入、Trace 留存清理与其他高危写操作仅限 admin
        return ADMIN;
    }

    /** 判断当前主体是否满足所需权限。 */
    public static boolean permits(AdminPrincipal principal, String required) {
        if (principal == null) return false;
        if (principal.master() || principal.scopes().contains(ADMIN)) return true;
        if (READ.equals(required)) {
            return !principal.scopes().isEmpty();
        }
        return principal.scopes().contains(required);
    }
}
