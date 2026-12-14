package com.lynn.gateway.observability;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.relay.RelayContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.springframework.stereotype.Component;

/**
 * 网关核心 Prometheus / Micrometer 指标采集。
 * 暴露在 {@code /actuator/prometheus}，供监控与告警使用。
 */
@Component
public class GatewayMetrics {
    private final MeterRegistry registry;

    public GatewayMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** 记录一次转发请求的结果、耗时和 token 用量。 */
    public void recordRelay(RelayContext ctx, int statusCode) {
        String protocol = ctx.traceProtocol();
        String model = ctx.model() != null ? ctx.model() : "unknown";
        String stream = Boolean.toString(ctx.stream());
        String status = Integer.toString(statusCode);
        String outcome = statusCode >= 200 && statusCode < 400 ? "success" : "error";

        Counter.builder("gateway_relay_requests_total")
                .description("Total gateway relay requests")
                .tag("protocol", protocol)
                .tag("model", model)
                .tag("stream", stream)
                .tag("status", status)
                .tag("outcome", outcome)
                .register(registry)
                .increment();

        Timer.builder("gateway_relay_duration_seconds")
                .description("Gateway relay end-to-end duration")
                .tag("protocol", protocol)
                .tag("model", model)
                .tag("stream", stream)
                .tag("outcome", outcome)
                .register(registry)
                .record(Duration.ofMillis(Math.max(0, ctx.elapsedMs())));

        Usage usage = ctx.usage();
        recordTokens(model, "input", usage.input);
        recordTokens(model, "output", usage.output);
        recordTokens(model, "cache_read", usage.cacheRead);
        recordTokens(model, "cache_write", usage.cacheWrite);
    }

    private void recordTokens(String model, String type, long count) {
        if (count <= 0) return;
        Counter.builder("gateway_relay_tokens_total")
                .description("Total LLM tokens processed by gateway")
                .tag("model", model)
                .tag("type", type)
                .register(registry)
                .increment(count);
    }
}
