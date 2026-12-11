package com.lynn.gateway.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class IdleTimeoutInputStreamTest {
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void stop() {
        scheduler.shutdownNow();
    }

    /**
     * 模拟 JDK HttpClient 的响应流：没有数据时 read 一直阻塞，close 会让阻塞中的 read 抛 IOException。
     * （PipedInputStream 的 close 不会唤醒阻塞的 read，不能用来测。）
     */
    static final class UpstreamLikeStream extends InputStream {
        private static final int CLOSED = -2;
        private final BlockingQueue<Integer> bytes = new LinkedBlockingQueue<>();

        void send(int b) {
            bytes.add(b);
        }

        @Override
        public int read() throws IOException {
            try {
                int b = bytes.take();
                if (b == CLOSED) throw new IOException("closed");
                return b;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }

        @Override
        public void close() {
            bytes.add(CLOSED);
        }
    }

    @Test
    void stalledReadFailsAfterTheTimeout() throws Exception {
        UpstreamLikeStream upstream = new UpstreamLikeStream();
        IdleTimeoutInputStream in = new IdleTimeoutInputStream(upstream, Duration.ofMillis(200), scheduler);
        upstream.send('a');
        assertThat(in.read()).isEqualTo('a');

        long start = System.nanoTime();
        // 上游不再发数据，read 应该在超时后失败，而不是一直卡住
        assertThatThrownBy(in::read).isInstanceOf(IdleTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(150), Duration.ofSeconds(2));
        // 超时之后再读也直接失败
        assertThatThrownBy(in::read).isInstanceOf(IdleTimeoutException.class);
    }

    @Test
    void timeSpentOutsideReadDoesNotCount() throws Exception {
        UpstreamLikeStream upstream = new UpstreamLikeStream();
        IdleTimeoutInputStream in = new IdleTimeoutInputStream(upstream, Duration.ofMillis(200), scheduler);
        upstream.send('a');
        upstream.send('b');
        assertThat(in.read()).isEqualTo('a');
        // 模拟往调用方写数据很慢：两次 read 之间隔了 3 倍超时
        Thread.sleep(600);
        assertThat(in.read()).isEqualTo('b');
    }
}
