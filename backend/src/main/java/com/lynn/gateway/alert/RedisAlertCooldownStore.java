package com.lynn.gateway.alert;

import com.lynn.gateway.cluster.RedisEnabledCondition;
import com.lynn.gateway.cluster.RedisProperties;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 基于 Redis {@code SET key 1 EX cooldownSeconds NX} 的多实例共享告警冷却存储：
 * 同一故障在多副本同时触发时，仅第一个拿到冷却锁的实例发送 Webhook，其余副本自动静默去重。
 */
@Component
@Primary
@Conditional(RedisEnabledCondition.class)
public class RedisAlertCooldownStore implements AlertCooldownStore {
    private static final Logger log = LoggerFactory.getLogger(RedisAlertCooldownStore.class);

    private final StringRedisTemplate redis;
    private final RedisProperties props;
    private final LocalAlertCooldownStore fallback = new LocalAlertCooldownStore();

    public RedisAlertCooldownStore(StringRedisTemplate redis, RedisProperties props) {
        this.redis = redis;
        this.props = props;
    }

    @Override
    public boolean tryAcquire(String cooldownKey, int cooldownSeconds) {
        if (cooldownSeconds <= 0) return true;
        String key = props.key("alert:cd:" + cooldownKey);
        try {
            Boolean ok = redis.opsForValue().setIfAbsent(key, "1", Duration.ofSeconds(cooldownSeconds));
            return Boolean.TRUE.equals(ok);
        } catch (DataAccessException e) {
            if (!props.isFailOpen()) throw e;
            log.warn("redis alert cooldown failed for {}, falling back to local: {}", cooldownKey, e.getMessage());
            return fallback.tryAcquire(cooldownKey, cooldownSeconds);
        }
    }
}
