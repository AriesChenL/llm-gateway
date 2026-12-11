package com.lynn.gateway.relay.filter;

import com.lynn.gateway.billing.BillingService;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 在请求发往上游之前，拒绝没配价格的模型和余额已用完的用户。 */
@Component
@Order(FilterOrder.QUOTA)
public class QuotaFilter implements RelayFilter {
    private final BillingService billing;

    public QuotaFilter(BillingService billing) {
        this.billing = billing;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        ctx.quoted(billing.authorize(ctx.apiKey().userId(), ctx.model()));
        chain.next(ctx);
    }
}
