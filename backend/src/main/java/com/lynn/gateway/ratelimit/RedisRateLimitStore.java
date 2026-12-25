package com.lynn.gateway.ratelimit;

import com.lynn.gateway.cluster.RedisEnabledCondition;
import com.lynn.gateway.cluster.RedisFailover;
import com.lynn.gateway.cluster.RedisProperties;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * 基于 Redis Lua 脚本的分布式每分钟固定窗口限流，多实例共享计数。
 *
 * <p>同时在 Hash 中记录当前 {@code rpm} 上限：若管理员修改了上限，下一次请求立即重置窗口并按新上限生效，
 * 与单机实现的语义保持完全一致。Redis 短暂不可用且开启 {@code failOpen} 时自动回退本机限流器。
 */
@Component
@Primary
@Conditional(RedisEnabledCondition.class)
public class RedisRateLimitStore implements RateLimitStore {
    private static final long WINDOW_MS = Duration.ofMinutes(1).toMillis();

    private static final DefaultRedisScript<Long> ACQUIRE_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local limit = tonumber(ARGV[1])
            local windowMs = tonumber(ARGV[2])
            local currentLimit = tonumber(redis.call('HGET', key, 'rpm'))
            local count = tonumber(redis.call('HGET', key, 'count'))
            if not currentLimit or currentLimit ~= limit or not count then
              redis.call('HSET', key, 'rpm', limit, 'count', 1)
              redis.call('PEXPIRE', key, windowMs)
              return 0
            end
            if count < limit then
              redis.call('HINCRBY', key, 'count', 1)
              return 0
            end
            local ttl = redis.call('PTTL', key)
            if ttl <= 0 then
              redis.call('HSET', key, 'rpm', limit, 'count', 1)
              redis.call('PEXPIRE', key, windowMs)
              return 0
            end
            return ttl
            """, Long.class);

    private static final DefaultRedisScript<Long> CHECK_TPM_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local limit = tonumber(ARGV[1])
            local currentLimit = tonumber(redis.call('HGET', key, 'tpm'))
            local used = tonumber(redis.call('HGET', key, 'used'))
            if not currentLimit or currentLimit ~= limit or not used then
              return 0
            end
            if used < limit then
              return 0
            end
            local ttl = redis.call('PTTL', key)
            if ttl <= 0 then
              return 0
            end
            return ttl
            """, Long.class);

    private static final DefaultRedisScript<Long> RECORD_TPM_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local limit = tonumber(ARGV[1])
            local delta = tonumber(ARGV[2])
            local windowMs = tonumber(ARGV[3])
            local currentLimit = tonumber(redis.call('HGET', key, 'tpm'))
            local ttl = redis.call('PTTL', key)
            if not currentLimit or currentLimit ~= limit or ttl <= 0 then
              redis.call('HSET', key, 'tpm', limit, 'used', delta)
              redis.call('PEXPIRE', key, windowMs)
              return delta
            end
            return redis.call('HINCRBY', key, 'used', delta)
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RedisProperties props;
    private final RedisFailover failover;
    private final LocalRateLimitStore fallback = new LocalRateLimitStore();

    public RedisRateLimitStore(StringRedisTemplate redis, RedisProperties props, RedisFailover failover) {
        this.redis = redis;
        this.props = props;
        this.failover = failover;
    }

    @Override
    public Optional<Duration> tryAcquire(long keyId, Integer rpmLimit) {
        String key = props.key("rl:" + keyId);
        return failover.call("rate limit", () -> {
            if (rpmLimit == null) {
                redis.delete(key);
                return Optional.empty();
            }
            long waitMs = redis.execute(ACQUIRE_SCRIPT, List.of(key),
                    Integer.toString(rpmLimit), Long.toString(WINDOW_MS));
            if (waitMs <= 0) return Optional.empty();
            return Optional.of(Duration.ofMillis(waitMs));
        }, () -> fallback.tryAcquire(keyId, rpmLimit));
    }

    @Override
    public Optional<Duration> checkTpm(long keyId, Integer tpmLimit) {
        String key = props.key("tpm:" + keyId);
        return failover.call("tpm check", () -> {
            if (tpmLimit == null) {
                redis.delete(key);
                return Optional.empty();
            }
            long waitMs = redis.execute(CHECK_TPM_SCRIPT, List.of(key), Integer.toString(tpmLimit));
            if (waitMs <= 0) return Optional.empty();
            return Optional.of(Duration.ofMillis(waitMs));
        }, () -> fallback.checkTpm(keyId, tpmLimit));
    }

    @Override
    public void recordTokens(long keyId, Integer tpmLimit, long tokens) {
        if (tpmLimit == null || tokens <= 0) return;
        String key = props.key("tpm:" + keyId);
        failover.run("tpm record", () -> {
            redis.execute(RECORD_TPM_SCRIPT, List.of(key),
                    Integer.toString(tpmLimit), Long.toString(tokens), Long.toString(WINDOW_MS));
        }, () -> fallback.recordTokens(keyId, tpmLimit, tokens));
    }
}
