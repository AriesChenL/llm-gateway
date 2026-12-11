package com.lynn.gateway.relay.filter;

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

/** 按 API Key 在后台配置的每分钟上限限流，超限返回 429 并带 Retry-After。 */
@Component
@Order(FilterOrder.RATE_LIMIT)
public class RateLimitFilter implements RelayFilter {
    private final KeyRateLimiter limiter;

    public RateLimitFilter(KeyRateLimiter limiter) {
        this.limiter = limiter;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        Optional<Duration> wait = limiter.tryAcquire(ctx.apiKey());
        if (wait.isPresent()) {
            throw new GatewayException(429, "rate_limit_error",
                    "this API key is limited to " + ctx.apiKey().rpmLimit() + " requests per minute")
                    .retryAfter(wait.get());
        }
        chain.next(ctx);
    }
}
