package com.lynn.gateway.relay.filter;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Attempt;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import com.lynn.gateway.relay.ResponseStreamer;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.routing.ChannelSelector;
import com.lynn.gateway.upstream.UpstreamClient;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 最后一个过滤器：按 {@link ChannelSelector} 给出的顺序尝试渠道。遇到 429、5xx 或连接失败就换下一个渠道，
 * 其他响应原样返回给调用方。
 */
@Component
@Order(FilterOrder.FORWARD)
public class ForwardFilter implements RelayFilter {
    private final ChannelRepository channels;
    private final ChannelSelector selector;
    private final UpstreamClient upstream;
    private final ResponseStreamer streamer;
    private final JsonMapper json;

    public ForwardFilter(ChannelRepository channels, ChannelSelector selector, UpstreamClient upstream,
                         ResponseStreamer streamer, JsonMapper json) {
        this.channels = channels;
        this.selector = selector;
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
        for (Channel channel : ordered) {
            if (tryChannel(ctx, channel)) return;
        }
        throw new GatewayException(502, "upstream_error", "all upstream channels failed, trace " + ctx.traceId());
    }

    /** @return 这个渠道的响应已经返回给调用方时为 true */
    private boolean tryChannel(RelayContext ctx, Channel channel) throws IOException {
        long started = System.nanoTime();
        String upstreamModel = channel.upstreamModel(ctx.model());
        ctx.body().put("model", upstreamModel);
        HttpResponse<InputStream> res;
        try {
            res = upstream.send(channel, ctx.protocol(), json.writeValueAsBytes(ctx.body()), ctx.request());
        } catch (IOException e) {
            ctx.attempted(new Attempt(channel.id(), 0, e.toString(), msSince(started)));
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        int status = res.statusCode();
        if (status == 429 || status >= 500) {
            String error;
            try (InputStream in = res.body()) {
                error = new String(in.readNBytes(2048), StandardCharsets.UTF_8);
            }
            ctx.attempted(new Attempt(channel.id(), status, error, msSince(started)));
            return false;
        }
        ctx.attempted(new Attempt(channel.id(), status, null, msSince(started)));
        ctx.servedBy(channel.id(), upstreamModel, status);
        streamer.relay(ctx, res);
        return true;
    }

    private static long msSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
