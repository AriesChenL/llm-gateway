package com.lynn.gateway.relay.filter;

import com.lynn.gateway.billing.BillingService;
import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import java.io.IOException;
import java.util.stream.Stream;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** 在请求发往上游之前，校验模型价格、用户余额与 API Key 周期预算（支持预算超限自动降级模型，免费模型豁免拦截）。 */
@Component
@Order(FilterOrder.QUOTA)
public class QuotaFilter implements RelayFilter {
    private static final long TYPICAL_MAX_OUTPUT = 4096;

    private final BillingService billing;

    public QuotaFilter(BillingService billing) {
        this.billing = billing;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        BillingService.Authorization auth = billing.authorize(ctx.apiKey(), ctx.model(), expectedUsage(ctx), ctx.startedAt());
        ctx.onFinish(() -> billing.release(auth.hold()));
        if (auth.downgradedModel() != null) {
            ctx.switchedModel(auth.downgradedModel(), "budget_fallback");
        }
        ctx.quoted(auth.quote());
        chain.next(ctx);
    }

    /** 占用额度用的用量预估：输出按请求上限估，但不超过常见长度，避免客户端随手填的大上限误伤并发。 */
    private static Usage expectedUsage(RelayContext ctx) {
        Usage usage = new Usage();
        usage.input = ctx.estimatedInputTokens();
        if (!ctx.isEmbedding()) {
            JsonNode body = ctx.body();
            long limit = Stream.of("max_tokens", "max_completion_tokens", "max_output_tokens")
                    .mapToLong(k -> body.path(k).asLong(0)).max().orElse(0);
            usage.output = limit > 0 ? Math.min(limit, TYPICAL_MAX_OUTPUT) : TYPICAL_MAX_OUTPUT;
        }
        return usage;
    }
}
