package com.lynn.gateway.alert;

import com.lynn.gateway.cluster.RedisEnabledCondition;
import com.lynn.gateway.cluster.RedisFailover;
import com.lynn.gateway.cluster.RedisProperties;
import java.time.Duration;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Primary;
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

    private final StringRedisTemplate redis;
    private final RedisProperties props;
    private final RedisFailover failover;
    private final LocalAlertCooldownStore fallback = new LocalAlertCooldownStore();

    public RedisAlertCooldownStore(StringRedisTemplate redis, RedisProperties props, RedisFailover failover) {
        this.redis = redis;
        this.props = props;
        this.failover = failover;
    }

    @Override
    public boolean tryAcquire(String cooldownKey, int cooldownSeconds) {
        if (cooldownSeconds <= 0) return true;
        String key = props.key("alert:cd:" + cooldownKey);
        return failover.call("alert cooldown", () -> {
            Boolean ok = redis.opsForValue().setIfAbsent(key, "1", Duration.ofSeconds(cooldownSeconds));
            return Boolean.TRUE.equals(ok);
        }, () -> fallback.tryAcquire(cooldownKey, cooldownSeconds));
    }
}
