package com.lynn.gateway.relay.filter;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.entity.ApiKeyEntity;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import com.lynn.gateway.repository.ApiKeyRepository;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 校验调用方的 API Key；库里只存它的哈希。 */
@Component
@Order(FilterOrder.AUTH)
public class AuthFilter implements RelayFilter {
    private final ApiKeyRepository keys;

    public AuthFilter(ApiKeyRepository keys) {
        this.keys = keys;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        String key = ctx.protocol().clientKey(ctx.request());
        if (key == null || key.isBlank()) throw unauthorized();
        ctx.authenticated(keys.findByKeyHashAndEnabledTrue(Hashing.sha256Hex(key))
                .map(ApiKeyEntity::toApiKey).orElseThrow(AuthFilter::unauthorized));
        chain.next(ctx);
    }

    private static GatewayException unauthorized() {
        return new GatewayException(401, "authentication_error", "invalid api key");
    }
}
