package com.lynn.gateway.relay.filter;

import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.observability.ClientAppDetector;
import com.lynn.gateway.observability.SessionHeaderExtractor;
import com.lynn.gateway.observability.StoredTraceHeaderSettings;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import java.io.IOException;
import java.time.Instant;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 校验调用方的 API Key（含启用状态与过期时间），并识别调用方客户端工具。 */
@Component
@Order(FilterOrder.AUTH)
public class AuthFilter implements RelayFilter {
    private final RelayCatalog catalog;
    private final StoredTraceHeaderSettings headerSettings;

    public AuthFilter(RelayCatalog catalog, StoredTraceHeaderSettings headerSettings) {
        this.catalog = catalog;
        this.headerSettings = headerSettings;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        String key = ctx.protocol().clientKey(ctx.request());
        if (key == null || key.isBlank()) throw unauthorized("invalid api key");
        ApiKey apiKey = catalog.apiKey(Hashing.sha256Hex(key)).orElseThrow(() -> unauthorized("invalid api key"));
        if (apiKey.isExpired(Instant.now())) {
            throw unauthorized("api key has expired");
        }
        ctx.authenticated(apiKey);
        ctx.clientApp(ClientAppDetector.detect(ctx.request()));
        SessionHeaderExtractor.Extracted extracted = SessionHeaderExtractor.extract(
                ctx.request(), headerSettings != null ? headerSettings.current() : null);
        ctx.session(extracted.sessionId(), extracted.customHeaders());
        if (extracted.sessionId() != null && !ctx.response().isCommitted()) {
            ctx.response().setHeader("x-session-id", extracted.sessionId());
        }
        chain.next(ctx);
    }

    private static GatewayException unauthorized(String message) {
        return new GatewayException(401, "authentication_error", message);
    }
}
