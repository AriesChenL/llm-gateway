package com.lynn.gateway.breaker;

import com.lynn.gateway.cluster.RedisEnabledCondition;
import com.lynn.gateway.cluster.RedisProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * 基于 Redis Lua 脚本的多实例共享渠道 TTFT 滑动窗口与软降级存储：
 * <ul>
 *   <li>跨副本共享最近 N 次成功请求的 TTFT 样本，使用 Redis 服务端 {@code TIME} 避免时钟漂移；</li>
 *   <li>任一副本观测到 P90 超阈值触发降权，全部副本路由立即将该慢渠道排到健康渠道之后；</li>
 *   <li>管理员手动恢复或删除渠道时，跨副本立即清除降权状态；</li>
 *   <li>Redis 异常且 {@code failOpen=true} 时自动回退本机实现。</li>
 * </ul>
 */
@Component
@Primary
@Conditional(RedisEnabledCondition.class)
public class RedisChannelLatencyStore implements ChannelLatencyStore {
    private static final Logger log = LoggerFactory.getLogger(RedisChannelLatencyStore.class);
    private static final long BASE_TTL_MS = Duration.ofHours(24).toMillis();

    /**
     * 原子写入一次 TTFT 并重算 P90 与软降级状态。
     * 返回：[newlyDegraded("0"/"1"), p90Ms(""), degradedUntilMs(""), samples]。
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> RECORD_SCRIPT = new DefaultRedisScript<>("""
            local stateKey = KEYS[1]
            local winKey = KEYS[2]

            local ttftMs = tonumber(ARGV[1])
            local enabled = ARGV[2] == '1'
            local windowSize = tonumber(ARGV[3])
            local minCalls = tonumber(ARGV[4])
            local thresholdMs = tonumber(ARGV[5])
            local degradeMs = tonumber(ARGV[6])
            local baseTtlMs = tonumber(ARGV[7])

            local t = redis.call('TIME')
            local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

            -- 窗口大小配置变化时清空旧样本重新累计
            local storedWin = tonumber(redis.call('HGET', stateKey, 'windowSize') or '0')
            if storedWin > 0 and storedWin ~= windowSize then
              redis.call('DEL', winKey)
            end
            redis.call('HSET', stateKey, 'windowSize', windowSize)

            redis.call('LPUSH', winKey, ttftMs)
            redis.call('LTRIM', winKey, 0, windowSize - 1)
            redis.call('PEXPIRE', winKey, baseTtlMs)

            local rawItems = redis.call('LRANGE', winKey, 0, -1)
            local count = #rawItems
            local nums = {}
            for i = 1, count do
              nums[i] = tonumber(rawItems[i])
            end
            table.sort(nums)
            local idx = math.ceil(count * 0.9)
            if idx < 1 then idx = 1 end
            if idx > count then idx = count end
            local p90 = nums[idx]

            local prevUntil = tonumber(redis.call('HGET', stateKey, 'degradedUntilMs') or '0')
            local wasDegraded = prevUntil > nowMs
            local newlyDegraded = 0
            local untilAfter = 0

            if not enabled then
              redis.call('HDEL', stateKey, 'degradedUntilMs')
            elseif count >= minCalls and p90 >= thresholdMs then
              untilAfter = nowMs + degradeMs
              redis.call('HSET', stateKey, 'degradedUntilMs', untilAfter)
              if not wasDegraded then newlyDegraded = 1 end
            elseif wasDegraded and p90 < thresholdMs * 0.8 then
              redis.call('HDEL', stateKey, 'degradedUntilMs')
            elseif wasDegraded then
              untilAfter = prevUntil
            else
              redis.call('HDEL', stateKey, 'degradedUntilMs')
            end

            local ttl = math.max(baseTtlMs, degradeMs + 60000)
            redis.call('PEXPIRE', stateKey, ttl)
            return { tostring(newlyDegraded), tostring(p90), untilAfter > 0 and tostring(untilAfter) or '', tostring(count) }
            """, List.class);

    /**
     * 原子读取当前软降级快照：[degraded("0"/"1"), p90Ms(""), degradedUntilMs(""), samples]。
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> SNAPSHOT_SCRIPT = new DefaultRedisScript<>("""
            local stateKey = KEYS[1]
            local winKey = KEYS[2]
            local enabled = ARGV[1] == '1'

            local t = redis.call('TIME')
            local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

            local rawItems = redis.call('LRANGE', winKey, 0, -1)
            local count = #rawItems
            local p90Str = ''
            if count > 0 then
              local nums = {}
              for i = 1, count do
                nums[i] = tonumber(rawItems[i])
              end
              table.sort(nums)
              local idx = math.ceil(count * 0.9)
              if idx < 1 then idx = 1 end
              if idx > count then idx = count end
              p90Str = tostring(nums[idx])
            end

            local untilMs = tonumber(redis.call('HGET', stateKey, 'degradedUntilMs') or '0')
            local degraded = enabled and untilMs > nowMs
            if not degraded and untilMs > 0 then
              redis.call('HDEL', stateKey, 'degradedUntilMs')
            end
            return { degraded and '1' or '0', p90Str, degraded and tostring(untilMs) or '', tostring(count) }
            """, List.class);

    /** 轻量化判断渠道当前是否处于降权期（路由热路径，仅 HGET + TIME，不排序窗口）。 */
    private static final DefaultRedisScript<Long> IS_DEGRADED_SCRIPT = new DefaultRedisScript<>("""
            local stateKey = KEYS[1]
            local untilMs = tonumber(redis.call('HGET', stateKey, 'degradedUntilMs') or '0')
            if untilMs <= 0 then
              return 0
            end
            local t = redis.call('TIME')
            local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            if untilMs > nowMs then
              return 1
            end
            redis.call('HDEL', stateKey, 'degradedUntilMs')
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RedisProperties props;
    private final LocalChannelLatencyStore fallback = new LocalChannelLatencyStore();

    public RedisChannelLatencyStore(StringRedisTemplate redis, RedisProperties props) {
        this.redis = redis;
        this.props = props;
    }

    @Override
    public RecordResult record(long channelId, int ttftMs, BreakerSettings.SlowRouting cfg) {
        try {
            int cap = Math.max(3, cfg.windowSize());
            List<?> raw = redis.execute(RECORD_SCRIPT,
                    List.of(stateKey(channelId), winKey(channelId)),
                    Integer.toString(ttftMs),
                    cfg.enabled() ? "1" : "0",
                    Integer.toString(cap),
                    Integer.toString(cfg.minimumCalls()),
                    Integer.toString(cfg.ttftThresholdMs()),
                    Long.toString(cfg.degradeDuration().toMillis()),
                    Long.toString(BASE_TTL_MS));
            if (raw.size() < 4) {
                return new RecordResult(false, ttftMs, null, 1);
            }
            boolean newlyDegraded = "1".equals(str(raw.get(0)));
            Integer p90 = parseIntOrNull(str(raw.get(1)));
            Instant until = parseInstantOrNull(str(raw.get(2)));
            int samples = Integer.parseInt(str(raw.get(3)));
            return new RecordResult(newlyDegraded, p90, until, samples);
        } catch (DataAccessException e) {
            if (!props.isFailOpen()) throw e;
            log.warn("redis latency record failed for channel {}, falling back to local: {}", channelId, e.getMessage());
            return fallback.record(channelId, ttftMs, cfg);
        }
    }

    @Override
    public boolean isDegraded(long channelId, BreakerSettings.SlowRouting cfg) {
        if (!cfg.enabled()) return false;
        try {
            Long res = redis.execute(IS_DEGRADED_SCRIPT, List.of(stateKey(channelId)));
            return res == 1L;
        } catch (DataAccessException e) {
            if (!props.isFailOpen()) throw e;
            log.warn("redis latency check failed for channel {}, falling back to local: {}", channelId, e.getMessage());
            return fallback.isDegraded(channelId, cfg);
        }
    }

    @Override
    public ChannelLatencyTracker.Snapshot snapshot(long channelId, BreakerSettings.SlowRouting cfg) {
        try {
            List<?> raw = redis.execute(SNAPSHOT_SCRIPT,
                    List.of(stateKey(channelId), winKey(channelId)),
                    cfg.enabled() ? "1" : "0");
            if (raw.size() < 4) return ChannelLatencyTracker.Snapshot.EMPTY;
            boolean degraded = "1".equals(str(raw.get(0)));
            Integer p90 = parseIntOrNull(str(raw.get(1)));
            Instant until = parseInstantOrNull(str(raw.get(2)));
            int samples = Integer.parseInt(str(raw.get(3)));
            return new ChannelLatencyTracker.Snapshot(degraded, p90, until, samples);
        } catch (DataAccessException e) {
            if (!props.isFailOpen()) throw e;
            log.warn("redis latency snapshot failed for channel {}, falling back to local: {}", channelId, e.getMessage());
            return fallback.snapshot(channelId, cfg);
        }
    }

    @Override
    public void reset(long channelId) {
        try {
            redis.delete(List.of(stateKey(channelId), winKey(channelId)));
        } catch (DataAccessException e) {
            if (!props.isFailOpen()) throw e;
            log.warn("redis latency reset failed for channel {}: {}", channelId, e.getMessage());
        }
        fallback.reset(channelId);
    }

    private String stateKey(long channelId) {
        return props.key("lat:" + channelId + ":state");
    }

    private String winKey(long channelId) {
        return props.key("lat:" + channelId + ":win");
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    private static Integer parseIntOrNull(String s) {
        return s.isBlank() ? null : Integer.parseInt(s);
    }

    private static Instant parseInstantOrNull(String s) {
        return s.isBlank() ? null : Instant.ofEpochMilli(Long.parseLong(s));
    }
}
