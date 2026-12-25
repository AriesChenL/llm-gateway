package com.lynn.gateway.relay;

import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.protocol.AnthropicMessagesAdapter;
import com.lynn.gateway.relay.filter.AuthFilter;
import com.lynn.gateway.relay.filter.ModelResolveFilter;
import com.lynn.gateway.relay.filter.RateLimitFilter;
import com.lynn.gateway.relay.filter.RequestBodyFilter;
import com.lynn.gateway.upstream.UpstreamClient;
import com.lynn.gateway.upstream.UpstreamResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Anthropic {@code count_tokens}：有 Anthropic 渠道就问上游要精确值，否则按文本长度估算。
 * 复用鉴权、限流与模型解析，但不计费、不写 trace。
 */
@Service
public class TokenCounter {
    private static final String PATH = "/v1/messages/count_tokens";

    private final List<RelayFilter> filters;
    private final AnthropicMessagesAdapter anthropic;
    private final RelayCatalog catalog;
    private final UpstreamClient upstream;
    private final JsonMapper json;

    public TokenCounter(AuthFilter auth, RequestBodyFilter body, RateLimitFilter rateLimit, ModelResolveFilter model,
                        AnthropicMessagesAdapter anthropic, RelayCatalog catalog, UpstreamClient upstream, JsonMapper json) {
        this.filters = List.of(auth, body, rateLimit, model);
        this.anthropic = anthropic;
        this.catalog = catalog;
        this.upstream = upstream;
        this.json = json;
    }

    public void count(HttpServletRequest req, HttpServletResponse res) throws IOException {
        RelayContext ctx = new RelayContext(anthropic, req, res);
        byte[] body;
        try {
            new RelayChain(filters).next(ctx);
            body = askUpstream(ctx).orElseGet(() -> json.writeValueAsBytes(
                    json.createObjectNode().put("input_tokens", Math.max(1, ctx.estimatedInputTokens()))));
        } catch (GatewayException e) {
            res.setStatus(e.status());
            body = anthropic.errorBody(e.type(), e.getMessage()).getBytes(StandardCharsets.UTF_8);
        } finally {
            ctx.finish();
        }
        res.setContentType("application/json");
        res.getOutputStream().write(body);
    }

    private Optional<byte[]> askUpstream(RelayContext ctx) {
        for (Channel channel : catalog.servingChannels(ctx.model())) {
            if (!channel.protocol().equals(anthropic.id())) continue;
            byte[] body = json.writeValueAsBytes(
                    anthropic.preparePassthroughBody(ctx.body(), channel.upstreamModel(ctx.model()), false));
            try {
                UpstreamResponse res = upstream.sendPath(channel, anthropic, PATH, body, false, ctx.request());
                try (InputStream in = res.body()) {
                    byte[] answer = ResponseStreamer.readAll(in);
                    if (res.status() == 200) return Optional.of(answer);
                }
            } catch (IOException e) {
                // 只是计数，问不到就退回估算
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
        return Optional.empty();
    }
}
