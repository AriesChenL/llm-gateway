package com.lynn.gateway.breaker;

import com.lynn.gateway.cluster.RedisEnabledCondition;
import com.lynn.gateway.cluster.RedisProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 基于 Redis Lua 脚本的多实例共享渠道熔断后端。
 *
 * <p>所有副本共享：
 * <ul>
 *   <li>渠道状态（CLOSED / OPEN / HALF_OPEN）、熔断截止时间与原因（使用 Redis 服务端时钟，避免节点时钟漂移）；</li>
 *   <li>半开试探名额（防止熔断到期后多副本同时放量冲击恢复中的上游）；</li>
 *   <li>滑动错误率窗口与最近调用历史（有状态的 {@link BreakerRule} 也能跨实例生效）；</li>
 *   <li>管理员手动恢复或配置变更即时对全部副本生效。</li>
 * </ul>
 * 当 Redis 短暂不可用且开启 {@code failOpen} 时，自动回退本机 Resilience4j 实现。
 */
@Component
@Primary
@Conditional(RedisEnabledCondition.class)
public class RedisChannelHealthBackend implements ChannelHealthBackend {
    private static final Logger log = LoggerFactory.getLogger(RedisChannelHealthBackend.class);
    private static final long BASE_TTL_MS = Duration.ofHours(24).toMillis();

    /** 原子申请渠道调用名额：1 表示允许，0 表示熔断中或半开名额已满。 */
    private static final DefaultRedisScript<Long> TRY_ACQUIRE_SCRIPT = new DefaultRedisScript<>("""
            local stateKey = KEYS[1]
            local halfOpenCalls = tonumber(ARGV[1])
            local ttlMs = tonumber(ARGV[2])
            local t = redis.call('TIME')
            local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

            local state = redis.call('HGET', stateKey, 'state')
            if not state or state == 'CLOSED' then
              return 1
            end

            if state == 'OPEN' then
              local openUntil = tonumber(redis.call('HGET', stateKey, 'openUntilMs') or '0')
              if nowMs < openUntil then
                return 0
              end
              redis.call('HSET', stateKey, 'state', 'HALF_OPEN', 'halfOpenInFlight', 1)
              redis.call('PEXPIRE', stateKey, ttlMs)
              return 1
            end

            if state == 'HALF_OPEN' then
              local inFlight = tonumber(redis.call('HGET', stateKey, 'halfOpenInFlight') or '0')
              if inFlight < halfOpenCalls then
                redis.call('HINCRBY', stateKey, 'halfOpenInFlight', 1)
                redis.call('PEXPIRE', stateKey, ttlMs)
                return 1
              end
              return 0
            end

            return 1
            """, Long.class);

    /** 归还半开试探名额（如调用方中途断开，本次调用不计入统计）。 */
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>("""
            local stateKey = KEYS[1]
            local state = redis.call('HGET', stateKey, 'state')
            if state == 'HALF_OPEN' then
              local inFlight = tonumber(redis.call('HGET', stateKey, 'halfOpenInFlight') or '0')
              if inFlight > 0 then
                redis.call('HINCRBY', stateKey, 'halfOpenInFlight', -1)
              end
            end
            return 1
            """, Long.class);

    /**
     * 原子写入调用结果并更新熔断状态。
     * 返回：0=未触发新熔断，1=扩展规则命中熔断，2=半开试探失败重开，3=错误率超阈值熔断。
     */
    private static final DefaultRedisScript<Long> RECORD_SCRIPT = new DefaultRedisScript<>("""
            local stateKey = KEYS[1]
            local winKey = KEYS[2]

            local fault = ARGV[1]
            local outcomeDesc = ARGV[2]
            local windowSize = tonumber(ARGV[3])
            local minimumCalls = tonumber(ARGV[4])
            local threshold = tonumber(ARGV[5])
            local openDurationMs = tonumber(ARGV[6])
            local tripOpenForMs = tonumber(ARGV[7])
            local tripReason = ARGV[8]
            local configSig = ARGV[9]
            local baseTtlMs = tonumber(ARGV[10])

            local t = redis.call('TIME')
            local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

            -- 错误率配置变化时清空旧窗口，但保留尚未到期的 OPEN 状态
            local storedSig = redis.call('HGET', stateKey, 'configSig')
            if storedSig and storedSig ~= configSig then
              redis.call('DEL', winKey)
              redis.call('HSET', stateKey, 'configSig', configSig)
            elseif not storedSig then
              redis.call('HSET', stateKey, 'configSig', configSig)
            end

            redis.call('LPUSH', winKey, fault)
            redis.call('LTRIM', winKey, 0, windowSize - 1)
            redis.call('PEXPIRE', winKey, baseTtlMs)

            local state = redis.call('HGET', stateKey, 'state') or 'CLOSED'
            local openUntil = tonumber(redis.call('HGET', stateKey, 'openUntilMs') or '0')
            local prevReason = redis.call('HGET', stateKey, 'reason') or ''
            local inFlight = tonumber(redis.call('HGET', stateKey, 'halfOpenInFlight') or '0')

            -- 1. 扩展规则命中：立即按规则时长熔断（不缩短已有更长熔断）
            if tripOpenForMs > 0 then
              local newUntil = nowMs + tripOpenForMs
              if state == 'OPEN' and openUntil > newUntil then
                return 0
              end
              local ttl = math.max(baseTtlMs, tripOpenForMs + 60000)
              redis.call('HSET', stateKey, 'state', 'OPEN', 'openUntilMs', newUntil, 'reason', tripReason, 'halfOpenInFlight', 0)
              redis.call('PEXPIRE', stateKey, ttl)
              return 1
            end

            -- 2. 半开试探结束
            if state == 'HALF_OPEN' then
              local nextInFlight = math.max(0, inFlight - 1)
              if fault == '1' then
                local newReason = '熔断到期后试探仍失败（' .. outcomeDesc .. '），继续熔断；上次原因：' .. prevReason
                local ttl = math.max(baseTtlMs, openDurationMs + 60000)
                redis.call('HSET', stateKey, 'state', 'OPEN', 'openUntilMs', nowMs + openDurationMs, 'reason', newReason, 'halfOpenInFlight', 0)
                redis.call('PEXPIRE', stateKey, ttl)
                return 2
              end
              if nextInFlight == 0 then
                redis.call('HSET', stateKey, 'state', 'CLOSED', 'halfOpenInFlight', 0)
                redis.call('HDEL', stateKey, 'openUntilMs', 'reason')
                redis.call('DEL', winKey)
              else
                redis.call('HSET', stateKey, 'halfOpenInFlight', nextInFlight)
              end
              redis.call('PEXPIRE', stateKey, baseTtlMs)
              return 0
            end

            -- 3. 正在熔断期内，保持 OPEN
            if state == 'OPEN' and openUntil > nowMs then
              return 0
            end

            -- 4. CLOSED 状态下按滑动窗口错误率判断
            local items = redis.call('LRANGE', winKey, 0, -1)
            local total = #items
            if total >= minimumCalls then
              local fails = 0
              for i = 1, total do
                if items[i] == '1' then
                  fails = fails + 1
                end
              end
              local rate = (fails * 100.0) / total
              if rate >= threshold then
                local newReason = string.format('最近 %d 次调用错误率 %.0f%%，超过阈值 %.0f%%', total, rate, threshold)
                local ttl = math.max(baseTtlMs, openDurationMs + 60000)
                redis.call('HSET', stateKey, 'state', 'OPEN', 'openUntilMs', nowMs + openDurationMs, 'reason', newReason, 'halfOpenInFlight', 0)
                redis.call('PEXPIRE', stateKey, ttl)
                return 3
              end
            end

            redis.call('HSET', stateKey, 'state', 'CLOSED', 'halfOpenInFlight', 0)
            redis.call('HDEL', stateKey, 'openUntilMs', 'reason')
            redis.call('PEXPIRE', stateKey, baseTtlMs)
            return 0
            """, Long.class);

    /**
     * 原子读取渠道当前健康状态与窗口统计，返回字符串列表：
     * [state, openUntilMs, reason, totalCalls, failedCalls]。
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> STATUS_SCRIPT = new DefaultRedisScript<>("""
            local stateKey = KEYS[1]
            local winKey = KEYS[2]
            local configSig = ARGV[1]

            local state = redis.call('HGET', stateKey, 'state') or 'CLOSED'
            local openUntil = redis.call('HGET', stateKey, 'openUntilMs') or ''
            local reason = redis.call('HGET', stateKey, 'reason') or ''
            local storedSig = redis.call('HGET', stateKey, 'configSig')

            local total = 0
            local fails = 0
            if not storedSig or storedSig == configSig then
              local items = redis.call('LRANGE', winKey, 0, -1)
              total = #items
              for i = 1, total do
                if items[i] == '1' then
                  fails = fails + 1
                end
              end
            end

            return { state, openUntil, reason, tostring(total), tostring(fails) }
            """, List.class);

    private record StoredOutcome(long atMs, int status, String errorBody, Long retryAfterMs,
                                 long elapsedMs, CallOutcome.Failure failure) {
        static StoredOutcome of(CallOutcome o) {
            return new StoredOutcome(
                    o.at().toEpochMilli(),
                    o.status(),
                    o.errorBody(),
                    o.retryAfter() == null ? null : o.retryAfter().toMillis(),
                    o.elapsed().toMillis(),
                    o.failure());
        }

        CallOutcome toOutcome(long channelId) {
            return new CallOutcome(
                    channelId,
                    Instant.ofEpochMilli(atMs),
                    status,
                    errorBody,
                    retryAfterMs == null ? null : Duration.ofMillis(retryAfterMs),
                    Duration.ofMillis(elapsedMs),
                    failure == null ? CallOutcome.Failure.NONE : failure);
        }
    }

    private final StringRedisTemplate redis;
    private final RedisProperties props;
    private final JsonMapper json;
    private final LocalChannelHealthBackend fallback = new LocalChannelHealthBackend();

    public RedisChannelHealthBackend(StringRedisTemplate redis, RedisProperties props, JsonMapper json) {
        this.redis = redis;
        this.props = props;
        this.json = json;
    }

    @Override
    public boolean tryAcquire(long channelId, BreakerSettings.ErrorRate config) {
        try {
            Long allowed = redis.execute(TRY_ACQUIRE_SCRIPT,
                    List.of(stateKey(channelId)),
                    Integer.toString(config.halfOpenCalls()),
                    Long.toString(BASE_TTL_MS));
            return allowed == null || allowed == 1L;
        } catch (DataAccessException e) {
            if (!props.isFailOpen()) throw e;
            log.warn("redis breaker tryAcquire failed for channel {}, falling back to local: {}", channelId, e.getMessage());
            return fallback.tryAcquire(channelId, config);
        }
    }

    @Override
    public void release(long channelId, BreakerSettings.ErrorRate config) {
        try {
            redis.execute(RELEASE_SCRIPT, List.of(stateKey(channelId)));
        } catch (DataAccessException e) {
            if (!props.isFailOpen()) throw e;
            log.warn("redis breaker release failed for channel {}, falling back to local: {}", channelId, e.getMessage());
            fallback.release(channelId, config);
        }
    }

    @Override
    public Optional<Trip> record(CallOutcome outcome, BreakerSettings.ErrorRate config,
                                 List<BreakerRule> rules, int historySize) {
        long id = outcome.channelId();
        try {
            List<CallOutcome> recent = appendAndReadHistory(id, outcome, historySize);
            CallHistory history = () -> recent;

            Optional<Trip> trip = rules.stream()
                    .map(rule -> rule.evaluate(outcome, history))
                    .flatMap(Optional::stream)
                    .max(Comparator.comparing(Trip::openFor));

            Long action = redis.execute(RECORD_SCRIPT,
                    List.of(stateKey(id), winKey(id)),
                    outcome.channelFault() ? "1" : "0",
                    LocalChannelHealthBackend.describe(outcome),
                    Integer.toString(config.windowSize()),
                    Integer.toString(config.minimumCalls()),
                    Float.toString(config.failureRateThreshold()),
                    Long.toString(config.openDuration().toMillis()),
                    trip.map(t -> Long.toString(t.openFor().toMillis())).orElse("0"),
                    trip.map(Trip::reason).orElse(""),
                    configSignature(config),
                    Long.toString(BASE_TTL_MS));

            if (action != null && action == 1L && trip.isPresent()) {
                log.warn("channel {} opened across cluster for {}: {}", id, trip.get().openFor(), trip.get().reason());
            } else if (action != null && (action == 2L || action == 3L)) {
                log.warn("channel {} opened across cluster (action={})", id, action);
            }
            return trip;
        } catch (DataAccessException e) {
            if (!props.isFailOpen()) throw e;
            log.warn("redis breaker record failed for channel {}, falling back to local: {}", id, e.getMessage());
            return fallback.record(outcome, config, rules, historySize);
        }
    }

    @Override
    public void reset(long channelId, BreakerSettings.ErrorRate config) {
        try {
            redis.delete(List.of(stateKey(channelId), winKey(channelId), histKey(channelId)));
        } catch (DataAccessException e) {
            if (!props.isFailOpen()) throw e;
            log.warn("redis breaker reset failed for channel {}: {}", channelId, e.getMessage());
        }
        fallback.reset(channelId, config);
    }

    @Override
    public void forget(long channelId, BreakerSettings.ErrorRate config) {
        try {
            redis.delete(List.of(stateKey(channelId), winKey(channelId), histKey(channelId)));
        } catch (DataAccessException e) {
            if (!props.isFailOpen()) throw e;
            log.warn("redis breaker forget failed for channel {}: {}", channelId, e.getMessage());
        }
        fallback.forget(channelId, config);
    }

    @Override
    public ChannelHealthStatus status(long channelId, BreakerSettings.ErrorRate config) {
        try {
            List<?> raw = redis.execute(STATUS_SCRIPT,
                    List.of(stateKey(channelId), winKey(channelId)),
                    configSignature(config));
            if (raw == null || raw.size() < 5) {
                return new ChannelHealthStatus(channelId, "CLOSED", -1f, 0, null, null);
            }
            String state = str(raw.get(0), "CLOSED");
            String openUntilStr = str(raw.get(1), "");
            String reasonStr = str(raw.get(2), "");
            int total = Integer.parseInt(str(raw.get(3), "0"));
            int fails = Integer.parseInt(str(raw.get(4), "0"));

            float rate = total < config.minimumCalls() ? -1f : (fails * 100f / total);
            boolean closed = "CLOSED".equals(state);
            Instant openUntil = closed || openUntilStr.isBlank() ? null : Instant.ofEpochMilli(Long.parseLong(openUntilStr));
            String reason = closed || reasonStr.isBlank() ? null : reasonStr;
            return new ChannelHealthStatus(channelId, state, rate, total, openUntil, reason);
        } catch (DataAccessException e) {
            if (!props.isFailOpen()) throw e;
            log.warn("redis breaker status failed for channel {}, falling back to local: {}", channelId, e.getMessage());
            return fallback.status(channelId, config);
        }
    }

    private List<CallOutcome> appendAndReadHistory(long channelId, CallOutcome outcome, int historySize) {
        String key = histKey(channelId);
        int cap = Math.max(1, historySize);
        String encoded = json.writeValueAsString(StoredOutcome.of(outcome));
        redis.opsForList().rightPush(key, encoded);
        redis.opsForList().trim(key, -cap, -1);
        redis.expire(key, Duration.ofMillis(BASE_TTL_MS));

        List<String> entries = redis.opsForList().range(key, 0, -1);
        if (entries == null || entries.isEmpty()) return List.of(outcome);
        List<CallOutcome> result = new ArrayList<>(entries.size());
        for (String item : entries) {
            try {
                result.add(json.readValue(item, StoredOutcome.class).toOutcome(channelId));
            } catch (RuntimeException ignored) {
                // 跳过历史格式不兼容的旧条目
            }
        }
        return List.copyOf(result);
    }

    private String stateKey(long channelId) {
        return props.key("cb:" + channelId + ":state");
    }

    private String winKey(long channelId) {
        return props.key("cb:" + channelId + ":win");
    }

    private String histKey(long channelId) {
        return props.key("cb:" + channelId + ":hist");
    }

    private static String configSignature(BreakerSettings.ErrorRate c) {
        return c.windowSize() + ":" + c.minimumCalls() + ":" + c.failureRateThreshold()
                + ":" + c.openDuration().toMillis() + ":" + c.halfOpenCalls();
    }

    private static String str(Object o, String fallback) {
        return o == null ? fallback : o.toString();
    }
}
