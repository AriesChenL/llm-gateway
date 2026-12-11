package com.lynn.gateway.relay.filter;

import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.ChannelHealthStatus;
import com.lynn.gateway.breaker.RetryAfter;
import com.lynn.gateway.breaker.Trip;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Attempt;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.relay.ClientDisconnectedException;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import com.lynn.gateway.relay.ResponseStreamer;
import com.lynn.gateway.relay.UpstreamStreamException;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.routing.ChannelSelector;
import com.lynn.gateway.upstream.UpstreamClient;
import com.lynn.gateway.upstream.UpstreamResponse;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 最后一个过滤器：按 {@link ChannelSelector} 给出的顺序尝试渠道，跳过熔断中的渠道。
 * 渠道故障（连接失败、超时、401/403、429、5xx）或命中熔断规则时换下一个渠道；
 * 其他错误属于调用方的请求问题，原样返回。每次调用的结果都交给 {@link ChannelHealth}。
 */
@Component
@Order(FilterOrder.FORWARD)
public class ForwardFilter implements RelayFilter {
    /** trace 里表示「渠道熔断中，被跳过」的状态码。 */
    public static final int SKIPPED_BY_BREAKER = -1;

    private final ChannelRepository channels;
    private final ChannelSelector selector;
    private final ChannelHealth health;
    private final UpstreamClient upstream;
    private final ResponseStreamer streamer;
    private final JsonMapper json;

    public ForwardFilter(ChannelRepository channels, ChannelSelector selector, ChannelHealth health,
                         UpstreamClient upstream, ResponseStreamer streamer, JsonMapper json) {
        this.channels = channels;
        this.selector = selector;
        this.health = health;
        this.upstream = upstream;
        this.streamer = streamer;
        this.json = json;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        String affinityKey = ctx.apiKey().id() + "\n" + ctx.model() + "\n" + ctx.protocol().conversationPrefix(ctx.body());
        List<Channel> candidates = channels.findServing(ctx.protocol().id(), ctx.model()).stream()
                .map(ChannelEntity::toChannel).toList();
        List<Channel> ordered = selector.order(candidates, affinityKey);
        if (ordered.isEmpty()) {
            throw new GatewayException(503, "model_not_available", "no channel serves model " + ctx.model());
        }
        ctx.protocol().prepare(ctx.body(), ctx.stream());
        boolean triedAny = false;
        for (Channel channel : ordered) {
            if (!health.tryAcquire(channel.id())) {
                ChannelHealthStatus status = health.status(channel.id());
                ctx.attempted(new Attempt(channel.id(), SKIPPED_BY_BREAKER, "熔断中：" + status.reason(), 0));
                continue;
            }
            triedAny = true;
            if (tryChannel(ctx, channel)) return;
        }
        if (!triedAny) {
            throw new GatewayException(503, "upstream_unavailable",
                    "all channels serving model " + ctx.model() + " are temporarily unavailable, trace " + ctx.traceId());
        }
        throw new GatewayException(502, "upstream_error", "all upstream channels failed, trace " + ctx.traceId());
    }

    /**
     * 调用一个已拿到熔断许可的渠道。每条出口都必须 record 或 release 一次，否则半开名额会被占住。
     *
     * @return 这个渠道的响应已经返回给调用方时为 true
     */
    private boolean tryChannel(RelayContext ctx, Channel channel) throws IOException {
        long started = System.nanoTime();
        String upstreamModel = channel.upstreamModel(ctx.model());
        ctx.body().put("model", upstreamModel);

        UpstreamResponse res;
        try {
            res = upstream.send(channel, ctx.protocol(), json.writeValueAsBytes(ctx.body()), ctx.stream(), ctx.request());
        } catch (IOException e) {
            CallOutcome.Failure failure = e instanceof HttpTimeoutException
                    ? CallOutcome.Failure.TIMEOUT : CallOutcome.Failure.CONNECT;
            health.record(CallOutcome.failed(channel.id(), failure, e.toString(), since(started)));
            ctx.attempted(new Attempt(channel.id(), 0, e.toString(), since(started).toMillis()));
            return false;
        } catch (InterruptedException e) {
            health.release(channel.id());
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (RuntimeException e) {
            health.release(channel.id());
            throw e;
        }

        int status = res.status();
        if (status >= 400) return handleError(ctx, channel, res, upstreamModel, started);

        ctx.attempted(new Attempt(channel.id(), status, null, since(started).toMillis()));
        ctx.servedBy(channel.id(), upstreamModel, status);
        try {
            streamer.relay(ctx, res);
            health.record(CallOutcome.response(channel.id(), status, null, null, since(started)));
        } catch (UpstreamStreamException e) {
            // 已经开始给调用方转发了，没法再换渠道，只能断开并记为渠道故障
            health.record(CallOutcome.failed(channel.id(), streamFailure(e), e.getMessage(), since(started)));
            throw e;
        } catch (ClientDisconnectedException | RuntimeException e) {
            health.release(channel.id());
            throw e;
        }
        return true;
    }

    /** 上游返回 4xx/5xx：交给熔断器判断，渠道故障就换下一个渠道，否则原样返回给调用方。 */
    private boolean handleError(RelayContext ctx, Channel channel, UpstreamResponse res,
                                String upstreamModel, long started) throws IOException {
        int status = res.status();
        byte[] body;
        try (InputStream in = res.body()) {
            body = ResponseStreamer.readAll(in);
        } catch (UpstreamStreamException e) {
            health.record(CallOutcome.failed(channel.id(), streamFailure(e), e.getMessage(), since(started)));
            ctx.attempted(new Attempt(channel.id(), status, e.getMessage(), since(started).toMillis()));
            return false;
        }
        String snippet = ResponseStreamer.snippet(body);
        Duration retryAfter = RetryAfter.parse(res.header("retry-after"), Instant.now());
        CallOutcome outcome = CallOutcome.response(channel.id(), status, snippet, retryAfter, since(started));
        Optional<Trip> trip = health.record(outcome);
        ctx.attempted(new Attempt(channel.id(), status, snippet, since(started).toMillis()));
        if (outcome.channelFault() || trip.isPresent()) return false;

        ctx.servedBy(channel.id(), upstreamModel, status);
        String contentType = res.header("content-type");
        streamer.relayError(ctx, status, contentType != null ? contentType : "application/json", body);
        return true;
    }

    private static CallOutcome.Failure streamFailure(UpstreamStreamException e) {
        return e.timedOut() ? CallOutcome.Failure.TIMEOUT : CallOutcome.Failure.STREAM_BROKEN;
    }

    private static Duration since(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos);
    }
}
