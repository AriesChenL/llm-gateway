package com.lynn.gateway.relay.filter;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import com.lynn.gateway.catalog.RelayCatalog;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 校验调用方的 API Key；库里只存它的哈希。 */
@Component
@Order(FilterOrder.AUTH)
public class AuthFilter implements RelayFilter {
    private final RelayCatalog catalog;

    public AuthFilter(RelayCatalog catalog) {
        this.catalog = catalog;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        String key = ctx.protocol().clientKey(ctx.request());
        if (key == null || key.isBlank()) throw unauthorized();
        ctx.authenticated(catalog.apiKey(Hashing.sha256Hex(key)).orElseThrow(AuthFilter::unauthorized));
        chain.next(ctx);
    }

    private static GatewayException unauthorized() {
        return new GatewayException(401, "authentication_error", "invalid api key");
    }
}
