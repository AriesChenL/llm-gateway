package com.lynn.gateway;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Guards /admin/** with a single admin token (Authorization: Bearer ...). */
@Configuration
public class AdminAuth implements WebMvcConfigurer, HandlerInterceptor {
    private final byte[] token;

    public AdminAuth(@Value("${gateway.admin-token}") String token) {
        if (token.length() < 16) throw new IllegalArgumentException("gateway.admin-token must be at least 16 chars");
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/admin/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        String auth = req.getHeader("Authorization");
        String given = auth != null && auth.startsWith("Bearer ") ? auth.substring(7) : "";
        if (MessageDigest.isEqual(token, given.getBytes(StandardCharsets.UTF_8))) return true;
        res.setStatus(401);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"invalid admin token\"}");
        return false;
    }
}
