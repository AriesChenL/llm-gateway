package com.lynn.gateway.relay.filter;

import com.lynn.gateway.billing.Quote;
import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.ChannelHealthStatus;
import com.lynn.gateway.breaker.RetryAfter;
import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Attempt;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.observability.TraceDiagnostics;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.protocol.ProtocolRegistry;
import com.lynn.gateway.protocol.embedding.EmbeddingAdapter;
import com.lynn.gateway.protocol.embedding.EmbeddingRegistry;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.relay.ChannelExecutionSupport;
import com.lynn.gateway.relay.ClientDisconnectedException;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import com.lynn.gateway.relay.ResponseStreamer;
import com.lynn.gateway.relay.UpstreamStreamException;
import com.lynn.gateway.routing.ChannelSelector;
import com.lynn.gateway.upstream.UpstreamClient;
import com.lynn.gateway.upstream.UpstreamResponse;
import com.lynn.gateway.upstream.sdk.SdkInvocationException;
import com.lynn.gateway.upstream.sdk.VendorSdkExecutor;
import com.lynn.gateway.upstream.sdk.VendorSdkRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 最后一个过滤器：按 {@link ChannelSelector} 给出的顺序尝试渠道，跳过熔断中的渠道。
 * <ul>
 *   <li>入口协议与目标渠道协议一致（如 OpenAI Chat → OpenAI Chat、OpenAI Responses → OpenAI Responses、
 *       Anthropic → Anthropic）时，走零损耗直通路径</li>
 *   <li>跨协议或原生厂商渠道（OpenAI Chat / OpenAI Responses / Anthropic / Gemini / DeepSeek / GLM）
 *       经统一 IR 调用各自厂商官方 Java SDK（{@link VendorSdkRegistry}）完成双向适配</li>
 * </ul>
 * 渠道故障（连接失败、超时、401/403、429、5xx）或命中熔断规则时自动切换下一个渠道；
 * 每次调用结果均上报 {@link ChannelHealth}。
 */
@Component
@Order(FilterOrder.FORWARD)
public class ForwardFilter implements RelayFilter {
    /** trace 里表示「渠道熔断中，被跳过」的状态码。 */
    public static final int SKIPPED_BY_BREAKER = ChannelExecutionSupport.SKIPPED_BY_BREAKER;

    private final RelayCatalog catalog;
    private final ChannelSelector selector;
    private final ChannelHealth health;
    private final UpstreamClient upstream;
    private final ResponseStreamer streamer;
    private final ProtocolRegistry protocols;
    private final EmbeddingRegistry embeddings;
    private final VendorSdkRegistry sdkRegistry;
    private final TraceDiagnostics traceDiagnostics;
    private final JsonMapper json;

    public ForwardFilter(RelayCatalog catalog, ChannelSelector selector, ChannelHealth health,
                         UpstreamClient upstream, ResponseStreamer streamer, ProtocolRegistry protocols,
                         EmbeddingRegistry embeddings, VendorSdkRegistry sdkRegistry,
                         TraceDiagnostics traceDiagnostics, JsonMapper json) {
        this.catalog = catalog;
        this.selector = selector;
        this.health = health;
        this.upstream = upstream;
        this.streamer = streamer;
        this.protocols = protocols;
        this.embeddings = embeddings;
        this.sdkRegistry = sdkRegistry;
        this.traceDiagnostics = traceDiagnostics;
        this.json = json;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        String primaryModel = ctx.model();
        List<String> modelChain = catalog.resolveFallbackChain(primaryModel);
        if (modelChain.isEmpty()) modelChain = List.of(primaryModel);
        boolean multiModel = modelChain.size() > 1;
        String convPrefix = ctx.isEmbedding()
                ? embeddingAffinityPrefix(ctx.body())
                : ctx.protocol().conversationPrefix(ctx.body());

        boolean anyChannelConfigured = false;
        boolean triedAny = false;
        boolean anyEmbeddingUnsupported = false;

        for (String candidateModel : modelChain) {
            boolean isFallback = !candidateModel.equals(primaryModel);
            ModelPrice candidatePrice = null;
            if (isFallback) {
                Optional<ModelPrice> priceOpt = catalog.price(candidateModel);
                if (priceOpt.isEmpty()) continue;
                candidatePrice = priceOpt.get();
            }

            String affinityKey = ctx.apiKey().id() + "\n" + candidateModel + "\n" + convPrefix;
            List<Channel> ordered = selector.order(catalog.servingChannels(candidateModel), affinityKey);
            if (ordered.isEmpty()) continue;
            anyChannelConfigured = true;

            CanonicalRequest decodedIr = null;
            String attemptModel = multiModel ? candidateModel : null;
            for (Channel channel : ordered) {
                ProtocolAdapter upstreamAdapter = protocols.require(channel.protocol());
                if (ctx.isEmbedding()) {
                    Optional<EmbeddingAdapter> embOpt = embeddings.find(upstreamAdapter.protocol());
                    if (embOpt.isEmpty()) {
                        anyEmbeddingUnsupported = true;
                        ctx.attempted(new Attempt(channel.id(), 0,
                                "protocol " + upstreamAdapter.id() + " does not support embeddings", 0, attemptModel));
                        continue;
                    }
                    if (!health.tryAcquire(channel.id())) {
                        ChannelHealthStatus status = health.status(channel.id());
                        ctx.attempted(new Attempt(channel.id(), SKIPPED_BY_BREAKER,
                                ChannelExecutionSupport.breakerSkipReason(status), 0, attemptModel));
                        continue;
                    }
                    triedAny = true;
                    if (tryEmbeddingChannel(ctx, channel, upstreamAdapter, embOpt.get(),
                            candidateModel, candidatePrice, isFallback, attemptModel)) {
                        return;
                    }
                    continue;
                }

                if (!health.tryAcquire(channel.id())) {
                    ChannelHealthStatus status = health.status(channel.id());
                    ctx.attempted(new Attempt(channel.id(), SKIPPED_BY_BREAKER,
                            ChannelExecutionSupport.breakerSkipReason(status), 0, attemptModel));
                    continue;
                }
                triedAny = true;
                boolean sameProtocol = ctx.protocol().id().equals(upstreamAdapter.id());
                if (sameProtocol) {
                    if (tryPassthroughChannel(ctx, channel, upstreamAdapter, candidateModel, candidatePrice, isFallback, attemptModel)) {
                        return;
                    }
                } else {
                    if (decodedIr == null) {
                        decodedIr = ctx.protocol().decodeRequest(ctx.body(), candidateModel, ctx.stream());
                    }
                    if (trySdkChannel(ctx, channel, upstreamAdapter, decodedIr, candidateModel, candidatePrice, isFallback, attemptModel)) {
                        return;
                    }
                }
            }
        }
        if (!anyChannelConfigured) {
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

    /** 向量化请求上游调用（同协议直通或跨协议转换），复用熔断、软降级与故障切换语义。 */
    private boolean tryEmbeddingChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                        EmbeddingAdapter embAdapter, String candidateModel, ModelPrice candidatePrice,
                                        boolean isFallback, String attemptModel) throws IOException {
        long started = System.nanoTime();
        String upstreamModel = channel.upstreamModel(candidateModel);
        ObjectNode outgoingBody;
        try {
            outgoingBody = embAdapter.buildRequest(ctx.body(), upstreamModel);
        } catch (GatewayException e) {
            health.release(channel.id());
            throw e;
        }
        ctx.deferPrefixSnapshot(() -> traceDiagnostics.captureEmbeddingBody(outgoingBody));
        String relativePath = embAdapter.upstreamPath(upstreamAdapter, upstreamModel);
        UpstreamResponse res = sendHttpChannel(ctx, channel, upstreamAdapter, relativePath, outgoingBody, false, started, attemptModel);
        if (res == null) return false;
        return finishHttpChannel(ctx, channel, upstreamAdapter, res, upstreamModel, started,
                candidateModel, candidatePrice, isFallback, attemptModel,
                () -> streamer.writeEmbeddingResponse(ctx, embAdapter, res, candidateModel));
    }

    private static String embeddingAffinityPrefix(ObjectNode body) {
        if (body == null) return "";
        String raw = body.path("input").toString();
        return raw.length() <= 256 ? raw : raw.substring(0, 256);
    }

    /** 同协议直通调用。每条出口都必须 record 或 release 一次，否则半开名额会被占住。 */
    private boolean tryPassthroughChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                          String candidateModel, ModelPrice candidatePrice, boolean isFallback,
                                          String attemptModel)
            throws IOException {
        long started = System.nanoTime();
        String upstreamModel = channel.upstreamModel(candidateModel);
        ObjectNode outgoingBody = upstreamAdapter.preparePassthroughBody(ctx.body(), upstreamModel, ctx.stream());
        ctx.deferPrefixSnapshot(() -> traceDiagnostics.captureBody(upstreamAdapter, outgoingBody));
        String relativePath = upstreamAdapter.upstreamPath(upstreamModel, ctx.stream());
        UpstreamResponse res = sendHttpChannel(ctx, channel, upstreamAdapter, relativePath, outgoingBody, ctx.stream(), started, attemptModel);
        if (res == null) return false;
        return finishHttpChannel(ctx, channel, upstreamAdapter, res, upstreamModel, started,
                candidateModel, candidatePrice, isFallback, attemptModel,
                () -> streamer.relay(ctx, upstreamAdapter, res));
    }

    @FunctionalInterface
    private interface ResponseWriter {
        void write() throws IOException;
    }

    private UpstreamResponse sendHttpChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                             String relativePath, ObjectNode outgoingBody, boolean stream,
                                             long started, String attemptModel) throws IOException {
        try {
            return upstream.sendPath(channel, upstreamAdapter, relativePath,
                    json.writeValueAsBytes(outgoingBody), stream, ctx.request());
        } catch (IOException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            CallOutcome.Failure failure = ChannelExecutionSupport.classifyIoFailure(e);
            health.record(CallOutcome.failed(channel.id(), failure, e.toString(), lat));
            ctx.attempted(new Attempt(channel.id(), 0, e.toString(), lat.toMillis(), attemptModel));
            return null;
        } catch (InterruptedException e) {
            health.release(channel.id());
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (RuntimeException e) {
            health.release(channel.id());
            throw e;
        }
    }

    private boolean finishHttpChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                      UpstreamResponse res, String upstreamModel, long started,
                                      String candidateModel, ModelPrice candidatePrice, boolean isFallback,
                                      String attemptModel, ResponseWriter writer) throws IOException {
        int status = res.status();
        if (status >= 400) {
            return handleError(ctx, channel, upstreamAdapter, res, upstreamModel, started,
                    candidateModel, candidatePrice, isFallback, attemptModel);
        }

        Duration lat = ChannelExecutionSupport.elapsedSince(started);
        commitFallbackIfNeeded(ctx, candidateModel, candidatePrice, isFallback);
        setFallbackHeaderIfNeeded(ctx);
        ctx.attempted(new Attempt(channel.id(), status, null, lat.toMillis(), attemptModel));
        ctx.servedBy(channel.id(), upstreamModel, status, channel.priceMultiplier());
        try {
            writer.write();
            Duration totalLat = ChannelExecutionSupport.elapsedSince(started);
            health.record(CallOutcome.response(channel.id(), status, null, null, totalLat));
            int ttft = ctx.ttftMs() != null ? ctx.ttftMs() : (int) Math.min(Integer.MAX_VALUE, totalLat.toMillis());
            health.recordTtft(channel.id(), channel.name(), ttft);
        } catch (UpstreamStreamException e) {
            health.record(CallOutcome.failed(channel.id(), ChannelExecutionSupport.classifyStreamFailure(e),
                    e.getMessage(), ChannelExecutionSupport.elapsedSince(started)));
            throw e;
        } catch (ClientDisconnectedException | RuntimeException e) {
            health.release(channel.id());
            throw e;
        }
        return true;
    }

    /** 通过目标厂商官方 Java SDK 调用上游并经统一 IR 双向适配。 */
    private boolean trySdkChannel(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                  CanonicalRequest canonicalRequest, String candidateModel, ModelPrice candidatePrice,
                                  boolean isFallback, String attemptModel) throws IOException {
        long started = System.nanoTime();
        String upstreamModel = channel.upstreamModel(candidateModel);
        VendorSdkExecutor sdk = sdkRegistry.require(upstreamAdapter.protocol());
        CanonicalRequest upstreamRequest = canonicalRequest.withModel(upstreamModel);
        ctx.deferPrefixSnapshot(() -> traceDiagnostics.captureUpstream(upstreamAdapter, upstreamRequest));
        String fallbackHeader = isFallback ? candidateModel : (ctx.fallbackFromModel() != null ? ctx.model() : null);

        try {
            if (ctx.stream()) {
                ctx.channelPriceMultiplier(channel.priceMultiplier());
                streamer.streamFromSdk(ctx, sdk, channel, upstreamRequest, candidateModel, fallbackHeader);
                Duration lat = ChannelExecutionSupport.elapsedSince(started);
                commitFallbackIfNeeded(ctx, candidateModel, candidatePrice, isFallback);
                ctx.attempted(new Attempt(channel.id(), 200, null, lat.toMillis(), attemptModel));
                ctx.servedBy(channel.id(), upstreamModel, 200, channel.priceMultiplier());
                health.record(CallOutcome.response(channel.id(), 200, null, null, lat));
                int ttft = ctx.ttftMs() != null ? ctx.ttftMs() : (int) Math.min(Integer.MAX_VALUE, lat.toMillis());
                health.recordTtft(channel.id(), channel.name(), ttft);
            } else {
                CanonicalResponse canonicalRes = sdk.complete(channel, upstreamRequest, ctx.request());
                Duration lat = ChannelExecutionSupport.elapsedSince(started);
                commitFallbackIfNeeded(ctx, candidateModel, candidatePrice, isFallback);
                setFallbackHeaderIfNeeded(ctx);
                ctx.attempted(new Attempt(channel.id(), 200, null, lat.toMillis(), attemptModel));
                ctx.servedBy(channel.id(), upstreamModel, 200, channel.priceMultiplier());
                streamer.writeCanonicalResponse(ctx, canonicalRes);
                health.record(CallOutcome.response(channel.id(), 200, null, null, ChannelExecutionSupport.elapsedSince(started)));
                health.recordTtft(channel.id(), channel.name(), (int) Math.min(Integer.MAX_VALUE, lat.toMillis()));
            }
            return true;
        } catch (SdkInvocationException e) {
            return handleSdkError(ctx, channel, upstreamModel, e, started,
                    candidateModel, candidatePrice, isFallback, attemptModel);
        } catch (UpstreamStreamException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            commitFallbackIfNeeded(ctx, candidateModel, candidatePrice, isFallback);
            ctx.attempted(new Attempt(channel.id(), 200, e.getMessage(), lat.toMillis(), attemptModel));
            ctx.servedBy(channel.id(), upstreamModel, 200, channel.priceMultiplier());
            health.record(CallOutcome.failed(channel.id(), ChannelExecutionSupport.classifyStreamFailure(e),
                    e.getMessage(), lat));
            throw e;
        } catch (ClientDisconnectedException | RuntimeException e) {
            health.release(channel.id());
            throw e;
        }
    }

    private boolean handleSdkError(RelayContext ctx, Channel channel, String upstreamModel,
                                   SdkInvocationException e, long started,
                                   String candidateModel, ModelPrice candidatePrice, boolean isFallback,
                                   String attemptModel) throws IOException {
        Duration lat = ChannelExecutionSupport.elapsedSince(started);
        if (!e.isHttpError()) {
            CallOutcome.Failure failure = e.failure() != null ? e.failure() : CallOutcome.Failure.CONNECT;
            health.record(CallOutcome.failed(channel.id(), failure, e.getMessage(), lat));
            ctx.attempted(new Attempt(channel.id(), 0, e.getMessage(), lat.toMillis(), attemptModel));
            return false;
        }
        int status = e.statusCode();
        String snippet = e.errorBody();
        ChannelExecutionSupport.HttpErrorDisposition disp = ChannelExecutionSupport.recordHttpError(
                health, channel.id(), status, snippet, e.retryAfter(), lat, true);
        ctx.attempted(new Attempt(channel.id(), status, snippet, lat.toMillis(), attemptModel));
        if (disp.shouldFailover()) return false;

        commitFallbackIfNeeded(ctx, candidateModel, candidatePrice, isFallback);
        setFallbackHeaderIfNeeded(ctx);
        ctx.servedBy(channel.id(), upstreamModel, status, channel.priceMultiplier());
        streamer.writeSdkClientError(ctx, status, snippet);
        return true;
    }

    /** 上游返回 4xx/5xx：交给熔断器判断，渠道故障就换下一个渠道，否则返回给调用方。 */
    private boolean handleError(RelayContext ctx, Channel channel, ProtocolAdapter upstreamAdapter,
                                UpstreamResponse res, String upstreamModel, long started,
                                String candidateModel, ModelPrice candidatePrice, boolean isFallback,
                                String attemptModel) throws IOException {
        int status = res.status();
        byte[] body;
        try (InputStream in = res.body()) {
            body = ResponseStreamer.readAll(in);
        } catch (UpstreamStreamException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(started);
            health.record(CallOutcome.failed(channel.id(), ChannelExecutionSupport.classifyStreamFailure(e),
                    e.getMessage(), lat));
            ctx.attempted(new Attempt(channel.id(), status, e.getMessage(), lat.toMillis(), attemptModel));
            return false;
        }
        Duration lat = ChannelExecutionSupport.elapsedSince(started);
        String snippet = ResponseStreamer.snippet(body);
        Duration retryAfter = RetryAfter.parse(res.header("retry-after"), Instant.now());
        ChannelExecutionSupport.HttpErrorDisposition disp = ChannelExecutionSupport.recordHttpError(
                health, channel.id(), status, snippet, retryAfter, lat, true);
        ctx.attempted(new Attempt(channel.id(), status, snippet, lat.toMillis(), attemptModel));
        if (disp.shouldFailover()) return false;

        commitFallbackIfNeeded(ctx, candidateModel, candidatePrice, isFallback);
        setFallbackHeaderIfNeeded(ctx);
        ctx.servedBy(channel.id(), upstreamModel, status, channel.priceMultiplier());
        String contentType = res.header("content-type");
        streamer.relayError(ctx, upstreamAdapter, status, contentType != null ? contentType : "application/json", body);
        return true;
    }

    /** 跨模型降级成功后更新上下文执行模型与计费报价（按实际执行模型计费）。 */
    private static void commitFallbackIfNeeded(RelayContext ctx, String candidateModel, ModelPrice candidatePrice,
                                               boolean isFallback) {
        if (!isFallback) return;
        ctx.switchedModel(candidateModel, "model_fallback");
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
