package com.lynn.gateway.relay;

import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.ChannelHealthStatus;
import com.lynn.gateway.breaker.Trip;
import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Optional;

/**
 * 生产转发（{@code ForwardFilter}）与管理端调试（{@code PlaygroundService}）共享的渠道执行与容灾判定支持：
 * 统一熔断跳过状态码、IO/流中断故障分类、以及上游 HTTP 4xx/5xx 熔断上报与故障切换判定口径，
 * 避免两条链路各自维护一套规则造成漂移。
 */
public final class ChannelExecutionSupport {
    /** trace 里表示「渠道熔断中，被跳过」的状态码。 */
    public static final int SKIPPED_BY_BREAKER = -1;

    public record HttpErrorDisposition(CallOutcome outcome, Optional<Trip> trip, boolean shouldFailover) {}

    private ChannelExecutionSupport() {}

    public static String breakerSkipReason(ChannelHealthStatus status) {
        return "熔断中：" + status.reason();
    }

    public static CallOutcome.Failure classifyIoFailure(IOException e) {
        return e instanceof HttpTimeoutException ? CallOutcome.Failure.TIMEOUT : CallOutcome.Failure.CONNECT;
    }

    public static CallOutcome.Failure classifyStreamFailure(UpstreamStreamException e) {
        return e.timedOut() ? CallOutcome.Failure.TIMEOUT : CallOutcome.Failure.STREAM_BROKEN;
    }

    public static Duration elapsedSince(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos);
    }

    public static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    /**
     * 统一评估上游非 2xx 响应：按需上报 {@link ChannelHealth} 并返回是否应切换下一候选渠道。
     *
     * @param recordHealth {@code true} 表示参与熔断器统计与容灾切换（正常转发与自动路由调试）；
     *                     {@code false} 表示定向单渠道直测（不污染熔断器且不触发切换）。
     */
    public static HttpErrorDisposition recordHttpError(ChannelHealth health,
                                                       long channelId,
                                                       int status,
                                                       String errorSnippet,
                                                       Duration retryAfter,
                                                       Duration latency,
                                                       boolean recordHealth) {
        CallOutcome outcome = CallOutcome.response(channelId, status, errorSnippet, retryAfter, latency);
        Optional<Trip> trip = recordHealth ? health.record(outcome) : Optional.empty();
        boolean shouldFailover = recordHealth && (outcome.channelFault() || trip.isPresent());
        return new HttpErrorDisposition(outcome, trip, shouldFailover);
    }
}
