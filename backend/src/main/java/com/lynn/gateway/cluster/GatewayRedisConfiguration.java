package com.lynn.gateway.cluster;

import com.lynn.gateway.admin.AdminTokenService;
import com.lynn.gateway.alert.AlertDispatcher;
import com.lynn.gateway.billing.AccountCache;
import com.lynn.gateway.breaker.StoredBreakerSettings;
import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.observability.StoredTraceHeaderSettings;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.RedisConnectionCommands;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * 可选 Redis 多实例协同配置：仅当 {@link RedisEnabledCondition} 成立时激活。
 *
 * <p>不依赖 Spring Boot 的无条件 Redis 自动配置，因此在未配置 {@code REDIS_URL} 时不会尝试连接本机 6379，
 * 也不会影响 {@code /actuator/health} 的健康状态。
 */
@Configuration
@Conditional(RedisEnabledCondition.class)
@EnableConfigurationProperties(RedisProperties.class)
public class GatewayRedisConfiguration {
    private static final Logger log = LoggerFactory.getLogger(GatewayRedisConfiguration.class);

    @Bean
    public LettuceConnectionFactory gatewayRedisConnectionFactory(RedisProperties props) {
        LettuceConnectionFactory factory = createConnectionFactory(props);
        log.info("Redis multi-instance mode enabled (prefix={}, failOpen={})", props.keyPrefix(), props.isFailOpen());
        return factory;
    }

    @Bean
    public StringRedisTemplate gatewayStringRedisTemplate(RedisConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }

    @Bean
    @Primary
    public RedisClusterBroadcaster redisClusterBroadcaster(StringRedisTemplate redis, RedisProperties props) {
        return new RedisClusterBroadcaster(redis, props);
    }

    @Bean
    public RedisMessageListenerContainer gatewayRedisMessageListenerContainer(
            RedisConnectionFactory factory,
            RedisClusterBroadcaster broadcaster,
            RelayCatalog catalog,
            StoredBreakerSettings breakerSettings,
            AlertDispatcher alertDispatcher,
            AccountCache accountCache,
            StoredTraceHeaderSettings traceHeaderSettings,
            AdminTokenService adminTokenService) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.addMessageListener(
                (Message message, byte[] _) -> handleClusterMessage(
                        new String(message.getBody(), StandardCharsets.UTF_8),
                        broadcaster.instanceId(), catalog, breakerSettings, alertDispatcher, accountCache,
                        traceHeaderSettings, adminTokenService),
                ChannelTopic.of(broadcaster.channel()));
        return container;
    }

    @Bean
    public HealthIndicator gatewayRedisHealthIndicator(StringRedisTemplate redis) {
        return () -> {
            try {
                String pong = redis.execute(RedisConnectionCommands::ping);
                return "PONG".equalsIgnoreCase(pong)
                        ? Health.up().withDetail("ping", pong).build()
                        : Health.down().withDetail("ping", String.valueOf(pong)).build();
            } catch (RuntimeException e) {
                return Health.down(e).build();
            }
        };
    }

    static void handleClusterMessage(String payload, String selfInstanceId,
                                     RelayCatalog catalog, StoredBreakerSettings breakerSettings,
                                     AlertDispatcher alertDispatcher, AccountCache accountCache) {
        handleClusterMessage(payload, selfInstanceId, catalog, breakerSettings, alertDispatcher, accountCache, null, null);
    }

    static void handleClusterMessage(String payload, String selfInstanceId,
                                     RelayCatalog catalog, StoredBreakerSettings breakerSettings,
                                     AlertDispatcher alertDispatcher, AccountCache accountCache,
                                     StoredTraceHeaderSettings traceHeaderSettings,
                                     AdminTokenService adminTokenService) {
        int sep = payload.indexOf('|');
        if (sep <= 0 || sep >= payload.length() - 1) return;
        String sender = payload.substring(0, sep);
        if (selfInstanceId.equals(sender)) return;

        String rawEvent = payload.substring(sep + 1);
        ClusterEvent event;
        try {
            event = ClusterEvent.valueOf(rawEvent);
        } catch (IllegalArgumentException e) {
            log.debug("ignoring unknown cluster event: {}", rawEvent);
            return;
        }
        try {
            if (event == ClusterEvent.BREAKER_SETTINGS) {
                breakerSettings.reload();
                log.debug("reloaded breaker settings from cluster event");
            } else if (event == ClusterEvent.ALERT_WEBHOOKS) {
                alertDispatcher.evictLocalCache();
                log.debug("evicted local alert webhook cache from cluster event");
            } else if (event == ClusterEvent.USERS) {
                accountCache.evictAllLocal();
                log.debug("evicted local account cache from cluster event");
            } else if (event == ClusterEvent.TRACE_HEADERS) {
                if (traceHeaderSettings != null) {
                    traceHeaderSettings.reload();
                    log.debug("reloaded trace header settings from cluster event");
                }
            } else if (event == ClusterEvent.ADMIN_TOKENS) {
                if (adminTokenService != null) {
                    adminTokenService.evictAllLocal();
                    log.debug("evicted local admin token cache from cluster event");
                }
            } else {
                event.catalogPart().ifPresent(part -> {
                    catalog.evictLocal(part);
                    log.debug("evicted local catalog cache {} from cluster event", part);
                });
            }
        } catch (RuntimeException e) {
            log.warn("failed to apply cluster event {}: {}", event, e.getMessage());
        }
    }

    public static LettuceConnectionFactory createConnectionFactory(RedisProperties props) {
        URI uri = URI.create(props.resolvedUrl());
        String scheme = uri.getScheme() == null ? "redis" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() != null ? uri.getHost() : "localhost";
        int port = uri.getPort() > 0 ? uri.getPort() : 6379;

        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration(host, port);
        String path = uri.getPath();
        if (path != null && path.length() > 1) {
            standalone.setDatabase(Integer.parseInt(path.substring(1)));
        }
        String rawUserInfo = uri.getRawUserInfo();
        if (rawUserInfo != null && !rawUserInfo.isEmpty()) {
            int colon = rawUserInfo.indexOf(':');
            if (colon >= 0) {
                String user = decode(rawUserInfo.substring(0, colon));
                String pass = decode(rawUserInfo.substring(colon + 1));
                if (!user.isEmpty()) standalone.setUsername(user);
                if (!pass.isEmpty()) standalone.setPassword(RedisPassword.of(pass));
            } else {
                standalone.setPassword(RedisPassword.of(decode(rawUserInfo)));
            }
        }

        LettuceClientConfiguration.LettuceClientConfigurationBuilder client = LettuceClientConfiguration.builder()
                .commandTimeout(props.commandTimeout());
        if ("rediss".equals(scheme)) {
            client.useSsl();
        }
        return new LettuceConnectionFactory(standalone, client.build());
    }

    private static String decode(String raw) {
        return URLDecoder.decode(raw, StandardCharsets.UTF_8);
    }
}
