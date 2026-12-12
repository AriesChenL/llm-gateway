package com.lynn.gateway.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/** 用管理员 token（Authorization: Bearer ...）保护 /admin/**，按常量时间比较防止时序攻击。 */
@Component
public class AdminAuthInterceptor implements HandlerInterceptor {
    private final byte[] token;

    public AdminAuthInterceptor(@Value("${gateway.admin-token}") String token) {
        if (token == null || token.isBlank() || token.length() < 8) {
            throw new IllegalArgumentException("gateway.admin-token must be at least 8 non-blank chars");
        }
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public boolean preHandle(@NonNull HttpServletRequest req, @NonNull HttpServletResponse res, @NonNull Object handler)
            throws Exception {
        String auth = req.getHeader("Authorization");
        String given = auth != null && auth.startsWith("Bearer ") ? auth.substring(7) : "";
        if (MessageDigest.isEqual(token, given.getBytes(StandardCharsets.UTF_8))) return true;
        res.setStatus(401);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"invalid admin token\"}");
        return false;
    }
}
