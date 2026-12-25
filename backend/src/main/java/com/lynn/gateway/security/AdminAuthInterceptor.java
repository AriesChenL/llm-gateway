package com.lynn.gateway.security;

import com.lynn.gateway.admin.AdminTokenService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * 保护 {@code /admin/**} 接口：
 * <ul>
 *   <li>优先按常量时间比对超级管理员 {@code GATEWAY_ADMIN_TOKEN}（拥有全部权限）；</li>
 *   <li>若不匹配则校验数据库签发的受控 Agent / CLI 管理令牌（{@code agw_adm_...}），并按 {@link AdminScope} 校验方法与路径权限；</li>
 *   <li>鉴权成功后将 {@link AdminPrincipal} 挂在请求属性上，供审计日志与 {@code /admin/auth/whoami} 使用。</li>
 * </ul>
 */
@Component
public class AdminAuthInterceptor implements HandlerInterceptor {
    public static final String PRINCIPAL_ATTR = AdminAuthInterceptor.class.getName() + ".PRINCIPAL";

    private static final Logger log = LoggerFactory.getLogger(AdminAuthInterceptor.class);
    private static final int RECOMMENDED_TOKEN_LENGTH = 24;

    private final byte[] masterToken;
    private final AdminTokenService tokenService;

    public AdminAuthInterceptor(String token) {
        this(token, null);
    }

    @Autowired
    public AdminAuthInterceptor(@Value("${gateway.admin-token}") String token, AdminTokenService tokenService) {
        if (token == null || token.isBlank() || token.length() < 8) {
            throw new IllegalArgumentException("gateway.admin-token must be at least 8 non-blank chars");
        }
        if (token.length() < RECOMMENDED_TOKEN_LENGTH) {
            log.warn("GATEWAY_ADMIN_TOKEN is shorter than {} chars, generate a stronger one with: openssl rand -hex 24",
                    RECOMMENDED_TOKEN_LENGTH);
        }
        this.masterToken = token.getBytes(StandardCharsets.UTF_8);
        this.tokenService = tokenService;
    }

    @Override
    public boolean preHandle(@NonNull HttpServletRequest req, @NonNull HttpServletResponse res, @NonNull Object handler)
            throws Exception {
        String auth = req.getHeader("Authorization");
        String given = auth != null && auth.startsWith("Bearer ") ? auth.substring(7).trim() : "";

        AdminPrincipal principal = null;
        if (!given.isEmpty() && MessageDigest.isEqual(masterToken, given.getBytes(StandardCharsets.UTF_8))) {
            principal = AdminPrincipal.MASTER;
        } else if (!given.isEmpty() && tokenService != null) {
            Optional<AdminPrincipal> found = tokenService.authenticate(given);
            if (found.isPresent()) {
                principal = found.get();
            }
        }

        if (principal == null) {
            if (!given.isEmpty()) log.warn("admin login rejected: invalid token from {}", req.getRemoteAddr());
            res.setStatus(401);
            res.setContentType("application/json;charset=UTF-8");
            res.getWriter().write("{\"error\":\"invalid admin token\"}");
            return false;
        }

        // 用命中的路由模板判断：原始 URI 可以靠百分号编码伪装成别的路径
        Object route = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String required = AdminScope.requiredScope(req.getMethod(),
                route != null ? route.toString() : req.getRequestURI());
        if (!AdminScope.permits(principal, required)) {
            res.setStatus(403);
            res.setContentType("application/json;charset=UTF-8");
            res.getWriter().write("{\"error\":\"insufficient_scope\",\"message\":\"token lacks required scope: "
                    + required + "\"}");
            return false;
        }

        req.setAttribute(PRINCIPAL_ATTR, principal);
        return true;
    }
}
