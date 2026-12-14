package com.lynn.gateway.relay.filter;

import com.lynn.gateway.billing.BillingService;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 在请求发往上游之前，校验模型价格、用户余额与 API Key 周期预算（支持预算超限自动降级模型，免费模型豁免拦截）。 */
@Component
@Order(FilterOrder.QUOTA)
public class QuotaFilter implements RelayFilter {
    private final BillingService billing;

    public QuotaFilter(BillingService billing) {
        this.billing = billing;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        BillingService.Authorization auth = billing.authorize(ctx.apiKey(), ctx.model(), ctx.startedAt());
        if (auth.downgradedModel() != null) {
            ctx.switchedModel(auth.downgradedModel(), "budget_fallback");
        }
        ctx.quoted(auth.quote());
        chain.next(ctx);
    }
}
