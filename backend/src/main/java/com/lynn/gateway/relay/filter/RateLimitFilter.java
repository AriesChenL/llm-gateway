package com.lynn.gateway.relay.filter;

import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.ratelimit.KeyRateLimiter;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 按 API Key 在后台配置的 RPM / TPM 上限限流，超限返回 429 并带 Retry-After。 */
@Component
@Order(FilterOrder.RATE_LIMIT)
public class RateLimitFilter implements RelayFilter {
    private final KeyRateLimiter limiter;
    private final RelayCatalog catalog;

    public RateLimitFilter(KeyRateLimiter limiter, RelayCatalog catalog) {
        this.limiter = limiter;
        this.catalog = catalog;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        Optional<Duration> rpmWait = limiter.tryAcquire(ctx.apiKey());
        if (rpmWait.isPresent()) {
            throw limited(ctx, ctx.apiKey().rpmLimit() + " requests per minute", rpmWait.get());
        }
        Optional<Duration> tpmWait = limiter.checkTpm(ctx.apiKey());
        if (tpmWait.isPresent()) {
            throw limited(ctx, ctx.apiKey().tpmLimit() + " tokens per minute", tpmWait.get());
        }
        chain.next(ctx);
    }

    /** 此时还没走到模型解析，补解析一次，让 trace 仍能按真实模型统计 429。 */
    private GatewayException limited(RelayContext ctx, String limit, Duration wait) {
        catalog.resolveModel(ctx.model()).ifPresent(ctx::resolvedModel);
        return new GatewayException(429, "rate_limit_error", "this API key is limited to " + limit).retryAfter(wait);
    }
}
