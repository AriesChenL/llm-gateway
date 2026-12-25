package com.lynn.gateway.relay.filter;

import com.lynn.gateway.billing.BillingService;
import com.lynn.gateway.billing.Quote;
import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.ChannelPermit;
import com.lynn.gateway.breaker.RetryAfter;
import com.lynn.gateway.breaker.Trip;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Attempt;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.observability.StoredTraceHeaderSettings;
import com.lynn.gateway.observability.TraceDiagnostics;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.protocol.ProtocolRegistry;
import com.lynn.gateway.protocol.embedding.EmbeddingAdapter;
import com.lynn.gateway.protocol.embedding.EmbeddingRegistry;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.relay.ChannelExecutionSupport;
import com.lynn.gateway.relay.FallbackRequestSanitizer;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import com.lynn.gateway.relay.ResponseFallbackTriggeredException;
import com.lynn.gateway.relay.ResponseStreamer;
import com.lynn.gateway.relay.UpstreamStreamException;
import com.lynn.gateway.routing.FallbackRoutePlanner;
import com.lynn.gateway.routing.FallbackTriggerMatcher;
import com.lynn.gateway.upstream.UpstreamClient;
import com.lynn.gateway.upstream.UpstreamResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 最后一个过滤器：按 {@link FallbackRoutePlanner} 展开的有序路由与自定义降级路径逐一尝试候选节点。
 * <ul>
 *   <li>入口协议与目标渠道协议一致（如 OpenAI Chat → OpenAI Chat、OpenAI Responses → OpenAI Responses、
 *       Anthropic → Anthropic）时，走零损耗直通路径</li>
 *   <li>跨协议时经统一 IR（{@link CanonicalRequest}）转成上游协议，响应再转回入口协议</li>
 *   <li>支持自定义混合节点（指定渠道 + 模型 / 模型自动选渠道）、按步忽略熔断、错误类型过滤，
 *       以及在响应提交前检测空响应与模型拒答并无感知切换下一步</li>
 * </ul>
 * 熔断名额由 {@link ChannelPermit} 持有，离开作用域自动归还；上游中途失败能不能换渠道，只看响应是否已经开始发给调用方。
 */
@Component
@Order(FilterOrder.FORWARD)
public class ForwardFilter implements RelayFilter {
    /** trace 里表示「渠道熔断中，被跳过」的状态码。 */
    public static final int SKIPPED_BY_BREAKER = ChannelExecutionSupport.SKIPPED_BY_BREAKER;

    /** 超过这个时长还没成功就不再换下一个渠道，避免调用方早已超时、网关还在继续花钱。 */
    private static final long MAX_FAILOVER_MS = Duration.ofMinutes(5).toMillis();

    private final FallbackRoutePlanner planner;
    private final ChannelHealth health;
    private final UpstreamClient upstream;
    private final ResponseStreamer streamer;
    private final ProtocolRegistry protocols;
    private final EmbeddingRegistry embeddings;
    private final TraceDiagnostics traceDiagnostics;
    private final StoredTraceHeaderSettings headerSettings;
    private final BillingService billing;
    private final JsonMapper json;

    public ForwardFilter(FallbackRoutePlanner planner, ChannelHealth health,
                         UpstreamClient upstream, ResponseStreamer streamer, ProtocolRegistry protocols,
                         EmbeddingRegistry embeddings,
                         TraceDiagnostics traceDiagnostics, StoredTraceHeaderSettings headerSettings,
                         BillingService billing, JsonMapper json) {
        this.planner = planner;
        this.health = health;
        this.upstream = upstream;
        this.streamer = streamer;
        this.protocols = protocols;
        this.embeddings = embeddings;
        this.traceDiagnostics = traceDiagnostics;
        this.headerSettings = headerSettings;
        this.billing = billing;
        this.json = json;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        String primaryModel = ctx.model();
        boolean useSessionAffinity = ctx.sessionId() != null
                && (headerSettings == null || headerSettings.current().sessionAffinityEnabled());
        String convPrefix = useSessionAffinity
                ? "session:" + ctx.sessionId()
                : (ctx.isEmbedding()
                        ? embeddingAffinityPrefix(ctx.body())
                        : ctx.protocol().conversationPrefix(ctx.body()));

        FallbackRoutePlanner.Plan plan = planner.plan(
                primaryModel, String.valueOf(ctx.apiKey().id()), convPrefix, true);

        boolean triedAny = false;
        boolean anyEmbeddingUnsupported = false;
        Map<String, CanonicalRequest> decodedIrByModel = new HashMap<>();
        AtomicReference<String> fallbackReasonRef = new AtomicReference<>(
                plan.customPolicy() ? "custom_fallback" : "model_fallback");

        for (int idx = 0; idx < plan.executions().size(); idx++) {
            FallbackRoutePlanner.StepExecution exec = plan.executions().get(idx);
            String candidateModel = exec.candidateModel();
            String attemptModel = plan.multiModel() ? candidateModel : null;

            if (exec.channel() == null) {
                ctx.attempted(new Attempt(exec.unavailableChannelId(), 0, exec.unavailableReason(), 0, attemptModel));
                continue;
            }

            Channel channel = exec.channel();
            if (exec.isFallbackModel() && exec.candidatePrice() != null && !exec.candidatePrice().isFree()
                    && ctx.quote().price().isFree() && !billing.canSpend(ctx.apiKey(), ctx.startedAt())) {
                ctx.attempted(new Attempt(channel.id(), 0, "余额或预算不足，不能从免费模型降级到付费模型", 0, attemptModel));
                continue;
            }
            boolean hasMoreCandidates = plan.hasMoreExecutableCandidates(idx);
            ProtocolAdapter upstreamAdapter = protocols.require(channel.protocol());

            EmbeddingAdapter embAdapter = null;
            if (ctx.isEmbedding()) {
                embAdapter = embeddings.find(upstreamAdapter.protocol()).orElse(null);
                if (embAdapter == null) {
                    anyEmbeddingUnsupported = true;
                    ctx.attempted(new Attempt(channel.id(), 0,
                            "protocol " + upstreamAdapter.id() + " does not support embeddings", 0, attemptModel));
                    continue;
                }
            }
            if (triedAny && ctx.elapsedMs() > MAX_FAILOVER_MS) {
                throw new GatewayException(504, "upstream_timeout",
                        "gave up after " + ctx.elapsedMs() / 1000 + "s without a usable channel, trace " + ctx.traceId());
            }
            boolean sameProtocol = ctx.protocol().id().equals(upstreamAdapter.id());
            // 先解码再占名额：请求本身有问题时不该消耗渠道的试探机会
            CanonicalRequest decodedIr = embAdapter != null || sameProtocol ? null
                    : decodedIrByModel.computeIfAbsent(candidateModel, m -> decode(ctx, m));

            Optional<ChannelPermit> acquired = exec.ignoreBreaker()
                    ? Optional.of(ChannelPermit.untracked()) : health.permit(channel.id());
            if (acquired.isEmpty()) {
                ctx.attempted(new Attempt(channel.id(), SKIPPED_BY_BREAKER,
                        ChannelExecutionSupport.breakerSkipReason(health.status(channel.id())), 0, attemptModel));
                continue;
            }
            triedAny = true;
            ctx.usage().clear();

            boolean channelSwitched = idx > 0;
            boolean modelSwitched = exec.isFallbackModel();
            boolean applySanitize = plan.sanitizeOnFallback() && (channelSwitched || modelSwitched);
            try (ChannelPermit permit = acquired.get()) {
                boolean done;
                if (embAdapter != null) {
                    done = tryEmbeddingChannel(ctx, channel, upstreamAdapter, embAdapter,
                            exec, permit, attemptModel, fallbackReasonRef.get());
                } else {
                    done = tryChatChannel(ctx, channel, upstreamAdapter, decodedIr, exec, permit,
                            hasMoreCandidates, applySanitize, channelSwitched, modelSwitched, attemptModel, fallbackReasonRef);
                }
                if (done) return;
            }
        }

        if (!plan.anyChannelConfigured()) {
            throw new GatewayException(503, "model_not_available", "no channel serves model " + primaryModel);
        }
        if (!triedAny) {
            if (anyEmbeddingUnsupported) {
                throw new GatewayException(400, "invalid_request_error",
                        "no configured channel for model " + primaryModel + " supports embeddings");
            }
            throw new GatewayException(503, "upstream_unavailable",
                    "all channels serving model " + primaryModel + " are temporarily unavailable, trace " + ctx.traceId());
        }
        throw new GatewayException(502, "upstream_error", "all upstream channels failed, trace " + ctx.traceId());
    }

    private static CanonicalRequest decode(RelayContext ctx, String model) {
        try {
            return ctx.protocol().decodeRequest(ctx.body(), model, ctx.stream());
        } catch (GatewayException e) {
            throw e;
        } catch (RuntimeException e) {
            throw GatewayException.badRequest("request parameters are invalid: " + e.getMessage());
        }
    }

    /**
     * 上游响应没能完整送达。还没向调用方发出任何内容就换下一个候选；
     * 已经发出一部分就只能继续抛出，由 {@code RelayService} 告知调用方内容不完整。
     */
    private static boolean failedMidResponse(RelayContext ctx, Channel channel, FallbackRoutePlanner.StepExecution exec,
                                             ChannelPermit permit, long started, boolean committed, String attemptModel,
                                             UpstreamStreamException e) throws UpstreamStreamException {
        Duration lat = ChannelExecutionSupport.elapsedSince(started);
        CallOutcome.Failure failure = ChannelExecutionSupport.classifyStreamFailure(e);
        permit.record(CallOutcome.failed(channel.id(), failure, e.getMessage(), lat));
        if (committed) throw e;
        ctx.attempted(new Attempt(channel.id(), 0, e.getMessage(), lat.toMillis(), attemptModel));
        if (!FallbackTriggerMatcher.shouldFallbackOnIoFailure(exec.triggers(), failure)) {
            throw new GatewayException(502, "upstream_error",
                    "upstream failed (" + failure + ") and did not match fallback triggers, trace " + ctx.traceId());
        }
        return false;
    }

    /** 开始向调用方输出前执行一次：切换计价模型、记录渠道与渠道级首字耗时，并让半开试探提前结算。 */
    private Runnable commitOnce(RelayContext ctx, Channel channel, FallbackRoutePlanner.StepExecution exec,
                                ChannelPermit permit, String upstreamModel, int status, long started,
                                String attemptModel, String fallbackReason, AtomicBoolean committed) {
        return () -> {
            if (!committed.compareAndSet(false, true)) return;
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            commitFallbackIfNeeded(ctx, exec.candidateModel(), exec.candidatePrice(), exec.isFallbackModel(), fallbackReason);
            setFallbackHeaderIfNeeded(ctx);
            ctx.attempted(new Attempt(channel.id(), status, null, lat.toMillis(), attemptModel));
            ctx.servedBy(channel.id(), upstreamModel, status, channel.priceMultiplier());
            permit.contentStarted(status, lat);
            // 非流式的耗时是整段生成时间，不能拿来判断渠道快慢
            if (ctx.stream()) {
                health.recordTtft(channel.id(), channel.name(), (int) Math.min(Integer.MAX_VALUE, lat.toMillis()));
            }
        };
    }

    /** 向量化请求上游调用（同协议直通或跨协议转换），复用熔断、软降级与故障切换语义。 */
    private boolean tryEmbeddingChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                        EmbeddingAdapter embAdapter, FallbackRoutePlanner.StepExecution exec,
                                        ChannelPermit permit, String attemptModel, String fallbackReason) throws IOException {
        long started = System.nanoTime();
        String candidateModel = exec.candidateModel();
        String upstreamModel = channel.upstreamModel(candidateModel);
        ObjectNode outgoingBody;
        try {
            outgoingBody = embAdapter.buildRequest(ctx.body(), upstreamModel);
        } catch (GatewayException e) {
            throw e;
        }
        ctx.deferPrefixSnapshot(() -> traceDiagnostics.captureEmbeddingBody(outgoingBody));
        String relativePath = embAdapter.upstreamPath(upstreamAdapter, upstreamModel);
        UpstreamResponse res = sendHttpChannel(ctx, channel, upstreamAdapter, relativePath, outgoingBody,
                false, started, permit, exec.triggers(), attemptModel, ctx.request());
        if (res == null) return false;
        return finishEmbeddingChannel(ctx, channel, upstreamAdapter, embAdapter, res, upstreamModel, started,
                exec, permit, attemptModel, fallbackReason);
    }

    private boolean finishEmbeddingChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                           EmbeddingAdapter embAdapter, UpstreamResponse res, String upstreamModel,
                                           long started, FallbackRoutePlanner.StepExecution exec, ChannelPermit permit,
                                           String attemptModel, String fallbackReason) throws IOException {
        int status = res.status();
        if (status >= 400) {
            return handleError(ctx, channel, upstreamAdapter, res, upstreamModel, started,
                    exec, permit, attemptModel, fallbackReason);
        }

        AtomicBoolean committed = new AtomicBoolean(false);
        try {
            streamer.writeEmbeddingResponse(ctx, embAdapter, res, exec.candidateModel(),
                    commitOnce(ctx, channel, exec, permit, upstreamModel, status, started, attemptModel, fallbackReason, committed));
            permit.record(CallOutcome.response(channel.id(), status, null, null, ChannelExecutionSupport.elapsedSince(started)));
            return true;
        } catch (UpstreamStreamException e) {
            return failedMidResponse(ctx, channel, exec, permit, started, committed.get(), attemptModel, e);
        }
    }

    private static String embeddingAffinityPrefix(ObjectNode body) {
        if (body == null) return "";
        String raw = body.path("input").toString();
        return raw.length() <= 256 ? raw : raw.substring(0, 256);
    }

    /** 对话请求：{@code decodedIr} 为 null 表示同协议直通，否则经统一 IR 转成上游协议。 */
    private boolean tryChatChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                   CanonicalRequest decodedIr, FallbackRoutePlanner.StepExecution exec,
                                   ChannelPermit permit, boolean hasMoreCandidates, boolean applySanitize,
                                   boolean channelSwitched, boolean modelSwitched, String attemptModel,
                                   AtomicReference<String> fallbackReasonRef) throws IOException {
        long started = System.nanoTime();
        String upstreamModel = channel.upstreamModel(exec.candidateModel());
        CanonicalRequest upstreamRequest = null;
        ObjectNode outgoingBody;
        HttpServletRequest upstreamClientReq = ctx.request();
        if (decodedIr == null) {
            outgoingBody = upstreamAdapter.preparePassthroughBody(ctx.body(), upstreamModel, ctx.stream());
            if (applySanitize) {
                outgoingBody = FallbackRequestSanitizer.sanitizePassthroughBody(
                        upstreamAdapter.protocol(), outgoingBody, channelSwitched, modelSwitched).body();
                upstreamClientReq = FallbackRequestSanitizer.sanitizeClientRequest(
                        upstreamAdapter.protocol(), ctx.request(), channelSwitched, modelSwitched);
            }
        } else {
            upstreamRequest = decodedIr.withModel(upstreamModel);
            if (applySanitize) {
                upstreamRequest = FallbackRequestSanitizer.sanitizeCanonicalRequest(
                        upstreamRequest, upstreamAdapter.protocol(), channelSwitched, modelSwitched);
            }
            outgoingBody = upstreamAdapter.encodeRequest(upstreamRequest);
        }
        final ObjectNode snapshotBody = outgoingBody;
        ctx.deferPrefixSnapshot(() -> traceDiagnostics.captureBody(upstreamAdapter, snapshotBody));
        UpstreamResponse res = sendHttpChannel(ctx, channel, upstreamAdapter,
                upstreamAdapter.upstreamPath(upstreamModel, ctx.stream()), outgoingBody,
                ctx.stream(), started, permit, exec.triggers(), attemptModel, upstreamClientReq);
        if (res == null) return false;
        int status = res.status();
        if (status >= 400) {
            return handleError(ctx, channel, upstreamAdapter, res, upstreamModel, started,
                    exec, permit, attemptModel, fallbackReasonRef.get());
        }

        AtomicBoolean committed = new AtomicBoolean(false);
        Runnable commit = commitOnce(ctx, channel, exec, permit, upstreamModel, status, started, attemptModel,
                fallbackReasonRef.get(), committed);
        try {
            if (upstreamRequest == null) {
                streamer.relay(ctx, upstreamAdapter, res, exec.candidateModel(), exec.triggers(), hasMoreCandidates, commit);
            } else {
                streamer.translate(ctx, upstreamAdapter, res, upstreamRequest, exec.candidateModel(),
                        exec.triggers(), hasMoreCandidates, commit);
            }
            permit.record(CallOutcome.response(channel.id(), status, null, null, ChannelExecutionSupport.elapsedSince(started)));
            return true;
        } catch (ResponseFallbackTriggeredException e) {
            // 内容质量（空响应/拒答）降级不算渠道宕机，记录原因后切换下一节点
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            ctx.attempted(new Attempt(channel.id(), status, e.detail(), lat.toMillis(), attemptModel));
            fallbackReasonRef.set(e.fallbackReasonCode());
            return false;
        } catch (UpstreamStreamException e) {
            return failedMidResponse(ctx, channel, exec, permit, started, committed.get(), attemptModel, e);
        }
    }

    private UpstreamResponse sendHttpChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                             String relativePath, ObjectNode outgoingBody, boolean stream,
                                             long started, ChannelPermit permit,
                                             FallbackPolicy.FallbackTriggers triggers,
                                             String attemptModel, HttpServletRequest upstreamClientReq) throws IOException {
        try {
            return upstream.sendPath(channel, upstreamAdapter, relativePath,
                    json.writeValueAsBytes(outgoingBody), stream, upstreamClientReq);
        } catch (IOException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            CallOutcome.Failure failure = ChannelExecutionSupport.classifyIoFailure(e);
            permit.record(CallOutcome.failed(channel.id(), failure, e.toString(), lat));
            ctx.attempted(new Attempt(channel.id(), 0, e.toString(), lat.toMillis(), attemptModel));
            if (!FallbackTriggerMatcher.shouldFallbackOnIoFailure(triggers, failure)) {
                throw new GatewayException(502, "upstream_error",
                        "upstream failed (" + failure + ") and did not match fallback triggers, trace " + ctx.traceId());
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (RuntimeException e) {
            throw e;
        }
    }

    /** 上游返回 4xx/5xx：交给熔断器与自定义触发条件共同判断，命中降级条件就切下一步，否则返回给调用方。 */
    private boolean handleError(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                UpstreamResponse res, String upstreamModel, long started,
                                FallbackRoutePlanner.StepExecution exec, ChannelPermit permit,
                                String attemptModel, String fallbackReason) throws IOException {
        int status = res.status();
        byte[] body;
        try (InputStream in = res.body()) {
            body = ResponseStreamer.readAll(in);
        } catch (UpstreamStreamException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            CallOutcome.Failure failure = ChannelExecutionSupport.classifyStreamFailure(e);
            permit.record(CallOutcome.failed(channel.id(), failure, e.getMessage(), lat));
            ctx.attempted(new Attempt(channel.id(), status, e.getMessage(), lat.toMillis(), attemptModel));
            if (!FallbackTriggerMatcher.shouldFallbackOnIoFailure(exec.triggers(), failure)) {
                throw new GatewayException(502, "upstream_error",
                        "upstream stream error did not match fallback triggers, trace " + ctx.traceId());
            }
            return false;
        }
        Duration lat = ChannelExecutionSupport.elapsedSince(started);
        String snippet = ResponseStreamer.snippet(body);
        Duration retryAfter = RetryAfter.parse(res.header("retry-after"), Instant.now());
        CallOutcome outcome = CallOutcome.response(channel.id(), status, snippet, retryAfter, lat);
        Optional<Trip> trip = permit.record(outcome);
        boolean defaultFailover = outcome.channelFault() || trip.isPresent();
        ctx.attempted(new Attempt(channel.id(), status, snippet, lat.toMillis(), attemptModel));
        if (FallbackTriggerMatcher.shouldFallbackOnHttpError(exec.triggers(), status, trip.isPresent(), defaultFailover)) {
            return false;
        }

        commitFallbackIfNeeded(ctx, exec.candidateModel(), exec.candidatePrice(), exec.isFallbackModel(), fallbackReason);
        setFallbackHeaderIfNeeded(ctx);
        ctx.servedBy(channel.id(), upstreamModel, status, channel.priceMultiplier());
        // 客户端靠这两个头决定等多久、要不要重试
        for (String name : List.of("retry-after", "x-should-retry")) {
            if (res.header(name) != null) ctx.response().setHeader(name, res.header(name));
        }
        String contentType = res.header("content-type");
        streamer.relayError(ctx, upstreamAdapter, status, contentType != null ? contentType : "application/json", body);
        return true;
    }

    /** 跨模型降级成功后更新上下文执行模型与计费报价（按实际执行模型计费）。 */
    private static void commitFallbackIfNeeded(RelayContext ctx, String candidateModel, ModelPrice candidatePrice,
                                               boolean isFallback, String fallbackReason) {
        if (!isFallback) return;
        ctx.switchedModel(candidateModel, fallbackReason != null ? fallbackReason : "model_fallback");
        if (candidatePrice != null && ctx.quote() != null) {
            ctx.quoted(new Quote(ctx.quote().account(), candidatePrice));
        }
    }

    private static void setFallbackHeaderIfNeeded(RelayContext ctx) {
        if (ctx.fallbackFromModel() != null && !ctx.response().isCommitted()) {
            ctx.response().setHeader("x-fallback-model", ctx.model());
        }
    }
}
