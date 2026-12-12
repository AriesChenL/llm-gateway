package com.lynn.gateway.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.Trip;
import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ChannelExecutionSupportTest {

    @Test
    void classifiesIoAndStreamFailuresConsistently() {
        assertThat(ChannelExecutionSupport.classifyIoFailure(new HttpTimeoutException("read timed out")))
                .isEqualTo(CallOutcome.Failure.TIMEOUT);
        assertThat(ChannelExecutionSupport.classifyIoFailure(new IOException("connection refused")))
                .isEqualTo(CallOutcome.Failure.CONNECT);

        assertThat(ChannelExecutionSupport.classifyStreamFailure(
                new UpstreamStreamException(new HttpTimeoutException("idle timeout"))))
                .isEqualTo(CallOutcome.Failure.TIMEOUT);
        assertThat(ChannelExecutionSupport.classifyStreamFailure(
                new UpstreamStreamException(new IOException("broken pipe"))))
                .isEqualTo(CallOutcome.Failure.STREAM_BROKEN);
    }

    @Test
    void recordHttpErrorFailsOverOnChannelFaultOrBreakerTripAndSkipsHealthWhenDirectPinned() {
        ChannelHealth health = mock(ChannelHealth.class);
        when(health.record(any())).thenReturn(Optional.empty());

        // 502 上游故障且启用熔断统计 → 上报并触发 failover
        var serverErr = ChannelExecutionSupport.recordHttpError(
                health, 1L, 502, "bad gateway", null, Duration.ofMillis(120), true);
        assertThat(serverErr.shouldFailover()).isTrue();
        verify(health).record(serverErr.outcome());

        // 400 客户端请求错误且未触发自定义熔断规则 → 上报但不 failover
        var clientErr = ChannelExecutionSupport.recordHttpError(
                health, 1L, 400, "invalid_request", null, Duration.ofMillis(50), true);
        assertThat(clientErr.shouldFailover()).isFalse();

        // 400 若命中自定义熔断规则触发 Trip → 应触发 failover
        when(health.record(any())).thenReturn(Optional.of(new Trip(Duration.ofMinutes(5), "custom-400")));
        var trippedClientErr = ChannelExecutionSupport.recordHttpError(
                health, 1L, 400, "custom overload", null, Duration.ofMillis(50), true);
        assertThat(trippedClientErr.shouldFailover()).isTrue();

        // 定向单渠道直测（recordHealth = false）→ 不上报熔断器也不触发 failover
        ChannelHealth untouched = mock(ChannelHealth.class);
        var directPinned = ChannelExecutionSupport.recordHttpError(
                untouched, 2L, 503, "service unavailable", null, Duration.ofMillis(90), false);
        assertThat(directPinned.shouldFailover()).isFalse();
        verify(untouched, never()).record(any());
    }
}
