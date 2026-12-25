package com.lynn.gateway.cluster;

import java.time.Duration;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * Redis 故障时统一回退本机实现。失败一次后几秒内直接走本机，
 * 否则一个请求要串行等好几次命令超时才能发往上游。
 */
@Component
@Conditional(RedisEnabledCondition.class)
public class RedisFailover {
    private static final Logger log = LoggerFactory.getLogger(RedisFailover.class);
    private static final long COOLDOWN_NANOS = Duration.ofSeconds(5).toNanos();

    private final boolean failOpen;
    private volatile long downUntilNanos = System.nanoTime();

    public RedisFailover(RedisProperties props) {
        this.failOpen = props.isFailOpen();
    }

    public <T> T call(String what, Supplier<T> redis, Supplier<T> local) {
        if (failOpen && System.nanoTime() - downUntilNanos < 0) return local.get();
        try {
            return redis.get();
        } catch (DataAccessException e) {
            if (!failOpen) throw e;
            downUntilNanos = System.nanoTime() + COOLDOWN_NANOS;
            log.warn("redis {} failed, using local state for the next few seconds: {}", what, e.getMessage());
            return local.get();
        }
    }

    public void run(String what, Runnable redis, Runnable local) {
        call(what, () -> {
            redis.run();
            return null;
        }, () -> {
            local.run();
            return null;
        });
    }
}
