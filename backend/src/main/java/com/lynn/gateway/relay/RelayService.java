package com.lynn.gateway.relay;

import com.lynn.gateway.billing.BillingService;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.observability.GatewayMetrics;
import com.lynn.gateway.observability.TraceDiagnostics;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.ratelimit.KeyRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 负责一次转发请求的完整生命周期：执行过滤器链，把失败转成对应协议格式的错误，
 * 并且无论中间发生什么，都会对可追踪的请求做结算（扣费 + 写 trace）。
 */
@Service
public class RelayService {
    private static final Logger log = LoggerFactory.getLogger(RelayService.class);

    private final List<RelayFilter> filters;
    private final BillingService billing;
    private final GatewayMetrics metrics;
    private final TraceDiagnostics traceDiagnostics;
    private final KeyRateLimiter rateLimiter;

    /** Spring 注入的过滤器已按 {@code @Order} 排好序。 */
    public RelayService(List<RelayFilter> filters, BillingService billing, GatewayMetrics metrics,
                        TraceDiagnostics traceDiagnostics, KeyRateLimiter rateLimiter) {
        this.filters = filters;
        this.billing = billing;
        this.metrics = metrics;
        this.traceDiagnostics = traceDiagnostics;
        this.rateLimiter = rateLimiter;
    }

    public void handle(ProtocolAdapter protocol, HttpServletRequest req, HttpServletResponse res) throws IOException {
        execute(new RelayContext(protocol, RelayOperation.CHAT, req, res));
    }

    /** 处理标准 OpenAI {@code POST /v1/embeddings} 向量化请求，完整复用鉴权、限流、路由、熔断、计费与 Trace 链路。 */
    public void handleEmbedding(ProtocolAdapter protocol, HttpServletRequest req, HttpServletResponse res) throws IOException {
        execute(new RelayContext(protocol, RelayOperation.EMBEDDING, req, res));
    }

    private void execute(RelayContext ctx) throws IOException {
        HttpServletResponse res = ctx.response();
        res.setHeader("x-trace-id", ctx.traceId().toString());
        try {
            new RelayChain(filters).next(ctx);
        } catch (GatewayException e) {
            ctx.failed(e.status(), e.getMessage());
            writeError(ctx, e);
        } catch (IOException e) {
            // 调用方断开或上游中途出错；已经拿到的用量照样计费并记录
            ctx.failed(null, e.toString());
        } finally {
            try {
                int status = ctx.statusCode() != null ? ctx.statusCode() : res.getStatus();
                if (ctx.traceable()) ctx.estimateMissingUsage();
                metrics.recordRelay(ctx, status);
                if (ctx.traceable()) settle(ctx);
            } finally {
                billing.release(ctx.hold());
            }
        }
    }

    private void settle(RelayContext ctx) {
        if (!ctx.hasPrefixSnapshotSource() && ctx.body() != null) {
            ctx.deferPrefixSnapshot(() -> ctx.isEmbedding()
                    ? traceDiagnostics.captureEmbeddingBody(ctx.body())
                    : traceDiagnostics.captureBody(ctx.protocol(), ctx.body()));
        }
        Usage u = ctx.usage();
        long totalTokens = Math.max(0, u.input) + Math.max(0, u.output)
                + Math.max(0, u.cacheRead) + Math.max(0, u.cacheWrite);
        if (totalTokens > 0) {
            rateLimiter.recordTokens(ctx.apiKey(), totalTokens);
        }
        BigDecimal cost = ctx.quote() == null
                ? BigDecimal.ZERO
                : billing.cost(ctx.quote(), ctx.usage(), ctx.channelPriceMultiplier(), ctx.startedAt());
        int finalDurationMs = ctx.elapsedMs();
        try {
            billing.submitSettlement(ctx.apiKey().userId(), cost, ctx.apiKey(), ctx.startedAt(),
                    () -> ctx.toLog(cost, finalDurationMs));
        } catch (RuntimeException e) {
            log.error("failed to settle trace {}, cost {} not charged", ctx.traceId(), cost, e);
        }
    }

    private static void writeError(RelayContext ctx, GatewayException e) throws IOException {
        HttpServletResponse res = ctx.response();
        if (res.isCommitted()) return;
        res.setStatus(e.status());
        res.setContentType("application/json");
        if (e.retryAfter() != null) {
            // Retry-After 只能写整秒，向上取整，至少 1 秒
            long seconds = Math.max(1, (e.retryAfter().toMillis() + 999) / 1000);
            res.setHeader("Retry-After", Long.toString(seconds));
        }
        res.getOutputStream().write(ctx.protocol().errorBody(e.type(), e.getMessage()).getBytes(StandardCharsets.UTF_8));
    }
}
