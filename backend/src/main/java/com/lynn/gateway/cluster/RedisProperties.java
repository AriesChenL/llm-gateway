package com.lynn.gateway.cluster;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 可选 Redis 多实例协同配置（{@code gateway.redis.*}）。
 *
 * <p>当 {@code enabled=true} 或配置了非空 {@code url}（且 {@code enabled} 未显式设为 {@code false}）时启用：
 * <ul>
 *   <li>分布式 API Key 限流（Lua 原子固定窗口）</li>
 *   <li>多实例共享渠道熔断状态与调用历史</li>
 *   <li>管理后台修改后的跨实例缓存失效与熔断配置广播（Pub/Sub）</li>
 * </ul>
 * 未配置时自动回退单机内存实现，零侵入本地开发与单机部署。
 */
@ConfigurationProperties("gateway.redis")
public record RedisProperties(
        Boolean enabled,
        String url,
        String keyPrefix,
        Duration commandTimeout,
        Boolean failOpen
) {
    public RedisProperties {
        if (keyPrefix == null || keyPrefix.isBlank()) keyPrefix = "llmgw";
        if (commandTimeout == null || commandTimeout.isZero() || commandTimeout.isNegative()) {
            commandTimeout = Duration.ofSeconds(2);
        }
        if (failOpen == null) failOpen = Boolean.TRUE;
    }

    /** 统一拼接带前缀的 Redis key / topic 名。 */
    public String key(String suffix) {
        String prefix = keyPrefix.replaceAll(":+$", "");
        return prefix + ":" + suffix;
    }

    /** 未配置 URL 但显式启用时回退本机默认地址。 */
    public String resolvedUrl() {
        return (url == null || url.isBlank()) ? "redis://localhost:6379" : url.trim();
    }

    public boolean isFailOpen() {
        return Boolean.TRUE.equals(failOpen);
    }
}
