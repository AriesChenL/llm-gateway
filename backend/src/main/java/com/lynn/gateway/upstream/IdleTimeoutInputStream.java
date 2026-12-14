package com.lynn.gateway.upstream;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.NonNull;

/**
 * 给上游响应体加空闲超时：一次 read 等待超过 {@code timeout} 就由后台任务关闭底层流，
 * 阻塞中的 read 随即抛出 {@link IdleTimeoutException}。
 *
 * <p>只统计「正在等上游数据」的时间，两次 read 之间我们往调用方写数据的时间不算，
 * 否则调用方网络慢时会误伤正常的上游。
 */
public class IdleTimeoutInputStream extends FilterInputStream {
    private final Duration timeout;
    private final long timeoutNanos;
    private final ScheduledFuture<?> watchdog;
    private final Runnable onTimeout;
    /** 当前这次 read 开始等待的时刻；不在 read 中时为 0。 */
    private volatile long waitingSince;
    private volatile boolean timedOut;

    public IdleTimeoutInputStream(InputStream in, Duration timeout, ScheduledExecutorService scheduler) {
        this(in, timeout, scheduler, null);
    }

    public IdleTimeoutInputStream(InputStream in, Duration timeout, ScheduledExecutorService scheduler, Runnable onTimeout) {
        super(in);
        this.timeout = timeout;
        this.timeoutNanos = timeout.toNanos();
        this.onTimeout = onTimeout;
        long checkEvery = Math.clamp(timeout.toMillis() / 4, 10, 1000);
        this.watchdog = scheduler.scheduleWithFixedDelay(this::check, checkEvery, checkEvery, TimeUnit.MILLISECONDS);
    }

    @Override
    public int read() throws IOException {
        begin();
        try {
            return super.read();
        } catch (IOException e) {
            throw translate(e);
        } finally {
            waitingSince = 0;
        }
    }

    @Override
    public int read(byte @NonNull [] b, int off, int len) throws IOException {
        begin();
        try {
            return super.read(b, off, len);
        } catch (IOException e) {
            throw translate(e);
        } finally {
            waitingSince = 0;
        }
    }

    @Override
    public void close() throws IOException {
        watchdog.cancel(false);
        super.close();
    }

    private void begin() throws IdleTimeoutException {
        if (timedOut) throw new IdleTimeoutException(timeout);
        waitingSince = System.nanoTime();
    }

    private IOException translate(IOException e) {
        return timedOut ? new IdleTimeoutException(timeout) : e;
    }

    private void check() {
        long since = waitingSince;
        if (since == 0 || System.nanoTime() - since < timeoutNanos) return;
        timedOut = true;
        watchdog.cancel(false);
        if (onTimeout != null) {
            try {
                // OkHttp 流只调 byteStream().close() 不会打断阻塞中的 socket read，必须取消底层 Call
                onTimeout.run();
            } catch (RuntimeException ignored) {
                // 忽略取消时的竞态异常
            }
        }
        try {
            in.close();
        } catch (IOException ignored) {
            // 已经在关闭了，不用处理
        }
    }
}
