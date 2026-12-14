package com.lynn.gateway.breaker;

import com.lynn.gateway.cluster.RedisEnabledCondition;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * 单机内存实现的渠道 TTFT 滑动窗口存储；同时作为 {@link RedisChannelLatencyStore} 在 {@code failOpen} 时的本地兜底。
 */
@Component
@Conditional(RedisEnabledCondition.Disabled.class)
public class LocalChannelLatencyStore implements ChannelLatencyStore {

    private static final class ChannelWindow {
        int[] samples;
        int cursor;
        int count;
        Instant degradedUntil;

        ChannelWindow(int capacity) {
            this.samples = new int[capacity];
        }

        void resizeIfNeeded(int capacity) {
            if (samples.length != capacity) {
                samples = new int[capacity];
                cursor = 0;
                count = 0;
            }
        }

        void add(int ttftMs) {
            samples[cursor] = ttftMs;
            cursor = (cursor + 1) % samples.length;
            if (count < samples.length) count++;
        }

        Integer p90() {
            if (count == 0) return null;
            int[] copy = Arrays.copyOf(samples, count);
            Arrays.sort(copy);
            int idx = Math.clamp((int) Math.ceil(count * 0.9) - 1, 0, count - 1);
            return copy[idx];
        }
    }

    private final Clock clock;
    private final Map<Long, ChannelWindow> windows = new ConcurrentHashMap<>();

    public LocalChannelLatencyStore() {
        this(Clock.systemUTC());
    }

    private LocalChannelLatencyStore(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    static LocalChannelLatencyStore withClock(Clock clock) {
        return new LocalChannelLatencyStore(clock);
    }

    @Override
    public RecordResult record(long channelId, int ttftMs, BreakerSettings.SlowRouting cfg) {
        int cap = Math.max(3, cfg.windowSize());
        ChannelWindow win = windows.computeIfAbsent(channelId, _ -> new ChannelWindow(cap));
        Instant now = clock.instant();
        synchronized (win) {
            win.resizeIfNeeded(cap);
            win.add(ttftMs);
            Integer p90 = win.p90();
            boolean wasDegraded = win.degradedUntil != null && now.isBefore(win.degradedUntil);
            boolean newlyDegraded = false;
            Instant untilAfter;

            if (!cfg.enabled()) {
                win.degradedUntil = null;
                untilAfter = null;
            } else if (win.count >= cfg.minimumCalls() && p90 != null && p90 >= cfg.ttftThresholdMs()) {
                win.degradedUntil = now.plus(cfg.degradeDuration());
                untilAfter = win.degradedUntil;
                newlyDegraded = !wasDegraded;
            } else if (wasDegraded && p90 != null && p90 < cfg.ttftThresholdMs() * 0.8) {
                // 回落至阈值 80% 以下时提前恢复，避免临界点抖动
                win.degradedUntil = null;
                untilAfter = null;
            } else {
                untilAfter = wasDegraded ? win.degradedUntil : null;
            }
            return new RecordResult(newlyDegraded, p90, untilAfter, win.count);
        }
    }

    @Override
    public boolean isDegraded(long channelId, BreakerSettings.SlowRouting cfg) {
        if (!cfg.enabled()) return false;
        ChannelWindow win = windows.get(channelId);
        if (win == null) return false;
        Instant now = clock.instant();
        synchronized (win) {
            if (win.degradedUntil != null && now.isBefore(win.degradedUntil)) return true;
            win.degradedUntil = null;
            return false;
        }
    }

    @Override
    public ChannelLatencyTracker.Snapshot snapshot(long channelId, BreakerSettings.SlowRouting cfg) {
        ChannelWindow win = windows.get(channelId);
        if (win == null) return ChannelLatencyTracker.Snapshot.EMPTY;
        Instant now = clock.instant();
        synchronized (win) {
            boolean degraded = cfg.enabled() && win.degradedUntil != null && now.isBefore(win.degradedUntil);
            if (!degraded) win.degradedUntil = null;
            return new ChannelLatencyTracker.Snapshot(degraded, win.p90(), degraded ? win.degradedUntil : null, win.count);
        }
    }

    @Override
    public void reset(long channelId) {
        windows.remove(channelId);
    }
}
