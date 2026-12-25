package com.lynn.gateway.relay;

import com.lynn.gateway.billing.BillingService;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.observability.GatewayMetrics;
import com.lynn.gateway.observability.TraceDiagnostics;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.protocol.endpoint.RelayOperation;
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

    /** 处理向量、决策等非对话请求，完整复用鉴权、限流、路由、熔断、计费与 Trace 链路；{@code protocol} 决定鉴权头与错误格式。 */
    public void handle(ProtocolAdapter protocol, RelayOperation operation, HttpServletRequest req, HttpServletResponse res)
            throws IOException {
        execute(new RelayContext(protocol, operation, req, res));
    }

    private void execute(RelayContext ctx) throws IOException {
        HttpServletResponse res = ctx.response();
        res.setHeader("x-trace-id", ctx.traceId().toString());
        boolean broken = false;
        try {
            new RelayChain(filters).next(ctx);
        } catch (GatewayException e) {
            ctx.failed(e.status(), e.getMessage());
            writeError(ctx, e);
        } catch (ClientDisconnectedException e) {
            // 已经拿到的用量照样计费并记录
            ctx.failed(null, e.toString());
        } catch (IOException e) {
            broken = true;
            ctx.failed(null, e.getMessage());
            tellClientItIsBroken(ctx, e);
        } finally {
            try {
                int status = ctx.statusCode() != null ? ctx.statusCode() : res.getStatus();
                if (ctx.traceable()) ctx.estimateMissingUsage();
                metrics.recordRelay(ctx, broken ? 502 : status);
                if (ctx.traceable()) settle(ctx);
            } finally {
                ctx.finish();
            }
        }
    }

    /** 上游中途出错：没开始响应就返回标准错误；流式已发出一部分则补一帧错误，避免半截内容被当成完整回答。 */
    private static void tellClientItIsBroken(RelayContext ctx, IOException e) {
        try {
            if (!ctx.response().isCommitted()) {
                ctx.failed(502, e.getMessage());
                writeError(ctx, new GatewayException(502, "upstream_error", "upstream failed, trace " + ctx.traceId()));
            } else if (ctx.stream() && !(e instanceof UpstreamStreamException u && u.clientInformed())) {
                // 先补一个换行，上游可能断在一行中间
                String frame = "\n" + ctx.protocol().streamErrorFrame("api_error",
                        "upstream stream ended unexpectedly, the response is incomplete, trace " + ctx.traceId());
                ctx.response().getOutputStream().write(frame.getBytes(StandardCharsets.UTF_8));
                ctx.response().flushBuffer();
            }
        } catch (IOException ignored) {
            // 调用方也断开了
        }
    }

    private void settle(RelayContext ctx) {
        if (!ctx.hasPrefixSnapshotSource() && ctx.body() != null) {
            ctx.deferPrefixSnapshot(() -> ctx.isChat()
                    ? traceDiagnostics.captureBody(ctx.protocol(), ctx.body())
                    : traceDiagnostics.captureEndpointBody(ctx.operation(), ctx.body()));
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
