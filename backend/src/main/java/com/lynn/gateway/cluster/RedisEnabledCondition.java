package com.lynn.gateway.cluster;

import org.jspecify.annotations.NonNull;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 判断是否启用 Redis 多实例协同模式：
 * <ul>
 *   <li>{@code gateway.redis.enabled=false}：强制关闭</li>
 *   <li>{@code gateway.redis.enabled=true}：强制启用</li>
 *   <li>未显式设置 {@code enabled} 时，只要 {@code gateway.redis.url}（环境变量 {@code REDIS_URL}）非空即自动启用</li>
 * </ul>
 */
public class RedisEnabledCondition implements Condition {
    @Override
    public boolean matches(@NonNull ConditionContext context, @NonNull AnnotatedTypeMetadata metadata) {
        Environment env = context.getEnvironment();
        String enabled = env.getProperty("gateway.redis.enabled");
        if (enabled != null && !enabled.isBlank()) {
            return Boolean.parseBoolean(enabled.trim());
        }
        String url = env.getProperty("gateway.redis.url");
        return url != null && !url.isBlank();
    }

    /** {@link RedisEnabledCondition} 的严格补集，确保单机实现与 Redis 实现互斥注册，不依赖扫描顺序。 */
    public static final class Disabled implements Condition {
        private static final RedisEnabledCondition ENABLED = new RedisEnabledCondition();

        @Override
        public boolean matches(@NonNull ConditionContext context, @NonNull AnnotatedTypeMetadata metadata) {
            return !ENABLED.matches(context, metadata);
        }
    }
}
