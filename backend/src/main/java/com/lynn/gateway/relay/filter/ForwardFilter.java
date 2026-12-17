package com.lynn.gateway.relay.filter;

import com.lynn.gateway.billing.Quote;
import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.ChannelHealthStatus;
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
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.relay.ChannelExecutionSupport;
import com.lynn.gateway.relay.ClientDisconnectedException;
import com.lynn.gateway.relay.FallbackRequestSanitizer;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import com.lynn.gateway.relay.ResponseFallbackTriggeredException;
import com.lynn.gateway.relay.ResponseQualityInspector;
import com.lynn.gateway.relay.ResponseStreamer;
import com.lynn.gateway.relay.UpstreamStreamException;
import com.lynn.gateway.routing.FallbackRoutePlanner;
import com.lynn.gateway.routing.FallbackTriggerMatcher;
import com.lynn.gateway.upstream.UpstreamClient;
import com.lynn.gateway.upstream.UpstreamResponse;
import com.lynn.gateway.upstream.sdk.SdkInvocationException;
import com.lynn.gateway.upstream.sdk.VendorSdkExecutor;
import com.lynn.gateway.upstream.sdk.VendorSdkRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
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
 *   <li>跨协议或原生厂商渠道经统一 IR 调用各自厂商官方 Java SDK（{@link VendorSdkRegistry}）完成双向适配</li>
 *   <li>支持自定义混合节点（指定渠道 + 模型 / 模型自动选渠道）、按步忽略熔断、错误类型过滤，
 *       以及在响应提交前检测空响应与模型拒答并无感知切换下一步</li>
 * </ul>
 * 每次占用熔断器许可（{@code tryAcquire}）的调用出口都必须 {@code record} 或 {@code release} 一次，否则半开名额会泄漏。
 */
@Component
@Order(FilterOrder.FORWARD)
public class ForwardFilter implements RelayFilter {
    /** trace 里表示「渠道熔断中，被跳过」的状态码。 */
    public static final int SKIPPED_BY_BREAKER = ChannelExecutionSupport.SKIPPED_BY_BREAKER;

    private final FallbackRoutePlanner planner;
    private final ChannelHealth health;
    private final UpstreamClient upstream;
    private final ResponseStreamer streamer;
    private final ProtocolRegistry protocols;
    private final EmbeddingRegistry embeddings;
    private final VendorSdkRegistry sdkRegistry;
    private final TraceDiagnostics traceDiagnostics;
    private final StoredTraceHeaderSettings headerSettings;
    private final JsonMapper json;

    public ForwardFilter(FallbackRoutePlanner planner, ChannelHealth health,
                         UpstreamClient upstream, ResponseStreamer streamer, ProtocolRegistry protocols,
                         EmbeddingRegistry embeddings, VendorSdkRegistry sdkRegistry,
                         TraceDiagnostics traceDiagnostics, StoredTraceHeaderSettings headerSettings,
                         JsonMapper json) {
        this.planner = planner;
        this.health = health;
        this.upstream = upstream;
        this.streamer = streamer;
        this.protocols = protocols;
        this.embeddings = embeddings;
        this.sdkRegistry = sdkRegistry;
        this.traceDiagnostics = traceDiagnostics;
        this.headerSettings = headerSettings;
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
            boolean hasMoreCandidates = plan.hasMoreExecutableCandidates(idx);
            ProtocolAdapter upstreamAdapter = protocols.require(channel.protocol());

            if (ctx.isEmbedding()) {
                Optional<EmbeddingAdapter> embOpt = embeddings.find(upstreamAdapter.protocol());
                if (embOpt.isEmpty()) {
                    anyEmbeddingUnsupported = true;
                    ctx.attempted(new Attempt(channel.id(), 0,
                            "protocol " + upstreamAdapter.id() + " does not support embeddings", 0, attemptModel));
                    continue;
                }
                boolean acquired = acquireIfNeeded(ctx, channel, exec.ignoreBreaker(), attemptModel);
                if (!exec.ignoreBreaker() && !acquired) {
                    continue;
                }
                triedAny = true;
                if (tryEmbeddingChannel(ctx, channel, upstreamAdapter, embOpt.get(),
                        exec, acquired, attemptModel, fallbackReasonRef.get())) {
                    return;
                }
                continue;
            }

            boolean acquired = acquireIfNeeded(ctx, channel, exec.ignoreBreaker(), attemptModel);
            if (!exec.ignoreBreaker() && !acquired) {
                continue;
            }
            triedAny = true;

            boolean sameProtocol = ctx.protocol().id().equals(upstreamAdapter.id());
            boolean channelSwitched = idx > 0;
            boolean modelSwitched = exec.isFallbackModel();
            boolean applySanitize = plan.sanitizeOnFallback() && (channelSwitched || modelSwitched);
            if (sameProtocol) {
                if (tryPassthroughChannel(ctx, channel, upstreamAdapter, exec, acquired,
                        hasMoreCandidates, applySanitize, channelSwitched, modelSwitched, attemptModel, fallbackReasonRef)) {
                    return;
                }
            } else {
                CanonicalRequest decodedIr = decodedIrByModel.computeIfAbsent(
                        candidateModel, m -> ctx.protocol().decodeRequest(ctx.body(), m, ctx.stream()));
                if (trySdkChannel(ctx, channel, upstreamAdapter, decodedIr, exec, acquired,
                        hasMoreCandidates, applySanitize, channelSwitched, modelSwitched, attemptModel, fallbackReasonRef)) {
                    return;
                }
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

    private boolean acquireIfNeeded(RelayContext ctx, Channel channel, boolean ignoreBreaker, String attemptModel) {
        if (ignoreBreaker) {
            return false;
        }
        if (!health.tryAcquire(channel.id())) {
            ChannelHealthStatus status = health.status(channel.id());
            ctx.attempted(new Attempt(channel.id(), SKIPPED_BY_BREAKER,
                    ChannelExecutionSupport.breakerSkipReason(status), 0, attemptModel));
            return false;
        }
        return true;
    }

    /** 向量化请求上游调用（同协议直通或跨协议转换），复用熔断、软降级与故障切换语义。 */
    private boolean tryEmbeddingChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                        EmbeddingAdapter embAdapter, FallbackRoutePlanner.StepExecution exec,
                                        boolean acquired, String attemptModel, String fallbackReason) throws IOException {
        long started = System.nanoTime();
        String candidateModel = exec.candidateModel();
        String upstreamModel = channel.upstreamModel(candidateModel);
        ObjectNode outgoingBody;
        try {
            outgoingBody = embAdapter.buildRequest(ctx.body(), upstreamModel);
        } catch (GatewayException e) {
            if (acquired) health.release(channel.id());
            throw e;
        }
        ctx.deferPrefixSnapshot(() -> traceDiagnostics.captureEmbeddingBody(outgoingBody));
        String relativePath = embAdapter.upstreamPath(upstreamAdapter, upstreamModel);
        UpstreamResponse res = sendHttpChannel(ctx, channel, upstreamAdapter, relativePath, outgoingBody,
                false, started, acquired, exec.triggers(), attemptModel, ctx.request());
        if (res == null) return false;
        return finishEmbeddingChannel(ctx, channel, upstreamAdapter, embAdapter, res, upstreamModel, started,
                exec, acquired, attemptModel, fallbackReason);
    }

    private boolean finishEmbeddingChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                           EmbeddingAdapter embAdapter, UpstreamResponse res, String upstreamModel,
                                           long started, FallbackRoutePlanner.StepExecution exec, boolean acquired,
                                           String attemptModel, String fallbackReason) throws IOException {
        int status = res.status();
        if (status >= 400) {
            return handleError(ctx, channel, upstreamAdapter, res, upstreamModel, started,
                    exec, acquired, attemptModel, fallbackReason);
        }

        Duration lat = ChannelExecutionSupport.elapsedSince(started);
        commitFallbackIfNeeded(ctx, exec.candidateModel(), exec.candidatePrice(), exec.isFallbackModel(), fallbackReason);
        setFallbackHeaderIfNeeded(ctx);
        ctx.attempted(new Attempt(channel.id(), status, null, lat.toMillis(), attemptModel));
        ctx.servedBy(channel.id(), upstreamModel, status, channel.priceMultiplier());
        try {
            streamer.writeEmbeddingResponse(ctx, embAdapter, res, exec.candidateModel());
            Duration totalLat = ChannelExecutionSupport.elapsedSince(started);
            if (acquired) health.record(CallOutcome.response(channel.id(), status, null, null, totalLat));
            int ttft = ctx.ttftMs() != null ? ctx.ttftMs() : (int) Math.min(Integer.MAX_VALUE, totalLat.toMillis());
            health.recordTtft(channel.id(), channel.name(), ttft);
        } catch (UpstreamStreamException e) {
            if (acquired) {
                health.record(CallOutcome.failed(channel.id(), ChannelExecutionSupport.classifyStreamFailure(e),
                        e.getMessage(), ChannelExecutionSupport.elapsedSince(started)));
            }
            throw e;
        } catch (ClientDisconnectedException | RuntimeException e) {
            if (acquired) health.release(channel.id());
            throw e;
        }
        return true;
    }

    private static String embeddingAffinityPrefix(ObjectNode body) {
        if (body == null) return "";
        String raw = body.path("input").toString();
        return raw.length() <= 256 ? raw : raw.substring(0, 256);
    }

    /** 同协议直通调用。每条出口都必须按 acquired 状态 record 或 release 一次，否则半开名额会被占住。 */
    private boolean tryPassthroughChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                          FallbackRoutePlanner.StepExecution exec, boolean acquired,
                                          boolean hasMoreCandidates, boolean applySanitize,
                                          boolean channelSwitched, boolean modelSwitched, String attemptModel,
                                          AtomicReference<String> fallbackReasonRef) throws IOException {
        long started = System.nanoTime();
        String candidateModel = exec.candidateModel();
        String upstreamModel = channel.upstreamModel(candidateModel);
        ObjectNode outgoingBody = upstreamAdapter.preparePassthroughBody(ctx.body(), upstreamModel, ctx.stream());
        HttpServletRequest upstreamClientReq = ctx.request();
        if (applySanitize) {
            outgoingBody = FallbackRequestSanitizer.sanitizePassthroughBody(
                    upstreamAdapter.protocol(), outgoingBody, channelSwitched, modelSwitched).body();
            upstreamClientReq = FallbackRequestSanitizer.sanitizeClientRequest(
                    upstreamAdapter.protocol(), ctx.request(), channelSwitched, modelSwitched);
        }
        final ObjectNode snapshotBody = outgoingBody;
        ctx.deferPrefixSnapshot(() -> traceDiagnostics.captureBody(upstreamAdapter, snapshotBody));
        String relativePath = upstreamAdapter.upstreamPath(upstreamModel, ctx.stream());
        UpstreamResponse res = sendHttpChannel(ctx, channel, upstreamAdapter, relativePath, outgoingBody,
                ctx.stream(), started, acquired, exec.triggers(), attemptModel, upstreamClientReq);
        if (res == null) return false;
        return finishPassthroughChannel(ctx, channel, upstreamAdapter, res, upstreamModel, started,
                exec, acquired, hasMoreCandidates, attemptModel, fallbackReasonRef);
    }

    private UpstreamResponse sendHttpChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                             String relativePath, ObjectNode outgoingBody, boolean stream,
                                             long started, boolean acquired,
                                             FallbackPolicy.FallbackTriggers triggers,
                                             String attemptModel, HttpServletRequest upstreamClientReq) throws IOException {
        try {
            return upstream.sendPath(channel, upstreamAdapter, relativePath,
                    json.writeValueAsBytes(outgoingBody), stream, upstreamClientReq);
        } catch (IOException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            CallOutcome.Failure failure = ChannelExecutionSupport.classifyIoFailure(e);
            if (acquired) health.record(CallOutcome.failed(channel.id(), failure, e.toString(), lat));
            ctx.attempted(new Attempt(channel.id(), 0, e.toString(), lat.toMillis(), attemptModel));
            if (!FallbackTriggerMatcher.shouldFallbackOnIoFailure(triggers, failure)) {
                throw new GatewayException(502, "upstream_error",
                        "upstream failed (" + failure + ") and did not match fallback triggers, trace " + ctx.traceId());
            }
            return null;
        } catch (InterruptedException e) {
            if (acquired) health.release(channel.id());
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (RuntimeException e) {
            if (acquired) health.release(channel.id());
            throw e;
        }
    }

    private boolean finishPassthroughChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                             UpstreamResponse res, String upstreamModel, long started,
                                             FallbackRoutePlanner.StepExecution exec, boolean acquired,
                                             boolean hasMoreCandidates, String attemptModel,
                                             AtomicReference<String> fallbackReasonRef) throws IOException {
        int status = res.status();
        if (status >= 400) {
            return handleError(ctx, channel, upstreamAdapter, res, upstreamModel, started,
                    exec, acquired, attemptModel, fallbackReasonRef.get());
        }

        AtomicBoolean committed = new AtomicBoolean(false);
        Runnable onBeforeCommit = () -> {
            if (!committed.compareAndSet(false, true)) return;
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            commitFallbackIfNeeded(ctx, exec.candidateModel(), exec.candidatePrice(),
                    exec.isFallbackModel(), fallbackReasonRef.get());
            setFallbackHeaderIfNeeded(ctx);
            ctx.attempted(new Attempt(channel.id(), status, null, lat.toMillis(), attemptModel));
            ctx.servedBy(channel.id(), upstreamModel, status, channel.priceMultiplier());
        };

        try {
            streamer.relay(ctx, upstreamAdapter, res, exec.candidateModel(),
                    exec.triggers(), hasMoreCandidates, onBeforeCommit);
            Duration totalLat = ChannelExecutionSupport.elapsedSince(started);
            if (acquired) health.record(CallOutcome.response(channel.id(), status, null, null, totalLat));
            int ttft = ctx.ttftMs() != null ? ctx.ttftMs() : (int) Math.min(Integer.MAX_VALUE, totalLat.toMillis());
            health.recordTtft(channel.id(), channel.name(), ttft);
            return true;
        } catch (ResponseFallbackTriggeredException e) {
            // 内容质量（空响应/拒答）降级不算渠道宕机，释放许可且记录原因后切换下一节点
            if (acquired) health.release(channel.id());
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            ctx.attempted(new Attempt(channel.id(), status, e.detail(), lat.toMillis(), attemptModel));
            fallbackReasonRef.set(e.fallbackReasonCode());
            return false;
        } catch (UpstreamStreamException e) {
            if (acquired) {
                health.record(CallOutcome.failed(channel.id(), ChannelExecutionSupport.classifyStreamFailure(e),
                        e.getMessage(), ChannelExecutionSupport.elapsedSince(started)));
            }
            throw e;
        } catch (ClientDisconnectedException | RuntimeException e) {
            if (acquired) health.release(channel.id());
            throw e;
        }
    }

    /** 通过目标厂商官方 Java SDK 调用上游并经统一 IR 双向适配。 */
    private boolean trySdkChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                  CanonicalRequest canonicalRequest, FallbackRoutePlanner.StepExecution exec,
                                  boolean acquired, boolean hasMoreCandidates, boolean applySanitize,
                                  boolean channelSwitched, boolean modelSwitched, String attemptModel,
                                  AtomicReference<String> fallbackReasonRef) throws IOException {
        long started = System.nanoTime();
        String candidateModel = exec.candidateModel();
        String upstreamModel = channel.upstreamModel(candidateModel);
        VendorSdkExecutor sdk = sdkRegistry.require(upstreamAdapter.protocol());
        CanonicalRequest upstreamRequest = canonicalRequest.withModel(upstreamModel);
        HttpServletRequest upstreamClientReq = ctx.request();
        if (applySanitize) {
            upstreamRequest = FallbackRequestSanitizer.sanitizeCanonicalRequest(
                    upstreamRequest, upstreamAdapter.protocol(), channelSwitched, modelSwitched);
            upstreamClientReq = FallbackRequestSanitizer.sanitizeClientRequest(
                    upstreamAdapter.protocol(), ctx.request(), channelSwitched, modelSwitched);
        }
        final CanonicalRequest snapshotRequest = upstreamRequest;
        ctx.deferPrefixSnapshot(() -> traceDiagnostics.captureUpstream(upstreamAdapter, snapshotRequest));
        String fallbackHeader = exec.isFallbackModel() ? candidateModel : (ctx.fallbackFromModel() != null ? ctx.model() : null);

        try {
            if (ctx.stream()) {
                ctx.channelPriceMultiplier(channel.priceMultiplier());
                streamer.streamFromSdk(ctx, sdk, channel, upstreamRequest, candidateModel, fallbackHeader,
                        exec.triggers(), hasMoreCandidates, upstreamClientReq);
                Duration lat = ChannelExecutionSupport.elapsedSince(started);
                commitFallbackIfNeeded(ctx, candidateModel, exec.candidatePrice(),
                        exec.isFallbackModel(), fallbackReasonRef.get());
                ctx.attempted(new Attempt(channel.id(), 200, null, lat.toMillis(), attemptModel));
                ctx.servedBy(channel.id(), upstreamModel, 200, channel.priceMultiplier());
                if (acquired) health.record(CallOutcome.response(channel.id(), 200, null, null, lat));
                int ttft = ctx.ttftMs() != null ? ctx.ttftMs() : (int) Math.min(Integer.MAX_VALUE, lat.toMillis());
                health.recordTtft(channel.id(), channel.name(), ttft);
            } else {
                CanonicalResponse canonicalRes = sdk.complete(channel, upstreamRequest, upstreamClientReq);
                Duration lat = ChannelExecutionSupport.elapsedSince(started);
                if (hasMoreCandidates && exec.triggers() != null && exec.triggers().needsResponseInspection()) {
                    ResponseQualityInspector.InspectionResult check =
                            ResponseQualityInspector.inspectCanonical(canonicalRes, exec.triggers());
                    if (check.rejected()) {
                        if (acquired) health.release(channel.id());
                        ctx.attempted(new Attempt(channel.id(), 200, check.detail(), lat.toMillis(), attemptModel));
                        fallbackReasonRef.set(check.fallbackReasonCode());
                        return false;
                    }
                }
                commitFallbackIfNeeded(ctx, candidateModel, exec.candidatePrice(),
                        exec.isFallbackModel(), fallbackReasonRef.get());
                setFallbackHeaderIfNeeded(ctx);
                ctx.attempted(new Attempt(channel.id(), 200, null, lat.toMillis(), attemptModel));
                ctx.servedBy(channel.id(), upstreamModel, 200, channel.priceMultiplier());
                streamer.writeCanonicalResponse(ctx, canonicalRes);
                if (acquired) {
                    health.record(CallOutcome.response(channel.id(), 200, null, null,
                            ChannelExecutionSupport.elapsedSince(started)));
                }
                health.recordTtft(channel.id(), channel.name(), (int) Math.min(Integer.MAX_VALUE, lat.toMillis()));
            }
            return true;
        } catch (ResponseFallbackTriggeredException e) {
            if (acquired) health.release(channel.id());
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            ctx.attempted(new Attempt(channel.id(), 200, e.detail(), lat.toMillis(), attemptModel));
            fallbackReasonRef.set(e.fallbackReasonCode());
            return false;
        } catch (SdkInvocationException e) {
            return handleSdkError(ctx, channel, upstreamModel, e, started,
                    exec, acquired, attemptModel, fallbackReasonRef.get());
        } catch (UpstreamStreamException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            commitFallbackIfNeeded(ctx, candidateModel, exec.candidatePrice(),
                    exec.isFallbackModel(), fallbackReasonRef.get());
            ctx.attempted(new Attempt(channel.id(), 200, e.getMessage(), lat.toMillis(), attemptModel));
            ctx.servedBy(channel.id(), upstreamModel, 200, channel.priceMultiplier());
            if (acquired) {
                health.record(CallOutcome.failed(channel.id(), ChannelExecutionSupport.classifyStreamFailure(e),
                        e.getMessage(), lat));
            }
            throw e;
        } catch (ClientDisconnectedException | RuntimeException e) {
            if (acquired) health.release(channel.id());
            throw e;
        }
    }

    private boolean handleSdkError(RelayContext ctx, Channel channel, String upstreamModel,
                                   SdkInvocationException e, long started,
                                   FallbackRoutePlanner.StepExecution exec, boolean acquired,
                                   String attemptModel, String fallbackReason) throws IOException {
        Duration lat = ChannelExecutionSupport.elapsedSince(started);
        if (!e.isHttpError()) {
            CallOutcome.Failure failure = e.failure() != null ? e.failure() : CallOutcome.Failure.CONNECT;
            if (acquired) health.record(CallOutcome.failed(channel.id(), failure, e.getMessage(), lat));
            ctx.attempted(new Attempt(channel.id(), 0, e.getMessage(), lat.toMillis(), attemptModel));
            if (!FallbackTriggerMatcher.shouldFallbackOnIoFailure(exec.triggers(), failure)) {
                throw new GatewayException(502, "upstream_error",
                        "upstream failed (" + failure + ") and did not match fallback triggers, trace " + ctx.traceId());
            }
            return false;
        }
        int status = e.statusCode();
        String snippet = e.errorBody();
        CallOutcome outcome = CallOutcome.response(channel.id(), status, snippet, e.retryAfter(), lat);
        Optional<Trip> trip = acquired ? health.record(outcome) : Optional.empty();
        boolean defaultFailover = outcome.channelFault() || trip.isPresent();
        ctx.attempted(new Attempt(channel.id(), status, snippet, lat.toMillis(), attemptModel));
        if (FallbackTriggerMatcher.shouldFallbackOnHttpError(exec.triggers(), status, trip.isPresent(), defaultFailover)) {
            return false;
        }

        commitFallbackIfNeeded(ctx, exec.candidateModel(), exec.candidatePrice(), exec.isFallbackModel(), fallbackReason);
        setFallbackHeaderIfNeeded(ctx);
        ctx.servedBy(channel.id(), upstreamModel, status, channel.priceMultiplier());
        streamer.writeSdkClientError(ctx, status, snippet);
        return true;
    }

    /** 上游返回 4xx/5xx：交给熔断器与自定义触发条件共同判断，命中降级条件就切下一步，否则返回给调用方。 */
    private boolean handleError(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                UpstreamResponse res, String upstreamModel, long started,
                                FallbackRoutePlanner.StepExecution exec, boolean acquired,
                                String attemptModel, String fallbackReason) throws IOException {
        int status = res.status();
        byte[] body;
        try (InputStream in = res.body()) {
            body = ResponseStreamer.readAll(in);
        } catch (UpstreamStreamException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            CallOutcome.Failure failure = ChannelExecutionSupport.classifyStreamFailure(e);
            if (acquired) health.record(CallOutcome.failed(channel.id(), failure, e.getMessage(), lat));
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
        Optional<Trip> trip = acquired ? health.record(outcome) : Optional.empty();
        boolean defaultFailover = outcome.channelFault() || trip.isPresent();
        ctx.attempted(new Attempt(channel.id(), status, snippet, lat.toMillis(), attemptModel));
        if (FallbackTriggerMatcher.shouldFallbackOnHttpError(exec.triggers(), status, trip.isPresent(), defaultFailover)) {
            return false;
        }

        commitFallbackIfNeeded(ctx, exec.candidateModel(), exec.candidatePrice(), exec.isFallbackModel(), fallbackReason);
        setFallbackHeaderIfNeeded(ctx);
        ctx.servedBy(channel.id(), upstreamModel, status, channel.priceMultiplier());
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
