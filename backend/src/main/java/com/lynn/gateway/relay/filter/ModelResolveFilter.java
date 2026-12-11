package com.lynn.gateway.relay.filter;

import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 把调用方发来的模型名（可能是别名）换成目录里的统一名；目录和别名里都没有的直接 404。 */
@Component
@Order(FilterOrder.MODEL)
public class ModelResolveFilter implements RelayFilter {
    private final RelayCatalog catalog;

    public ModelResolveFilter(RelayCatalog catalog) {
        this.catalog = catalog;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        String canonical = catalog.resolveModel(ctx.model()).orElseThrow(() ->
                new GatewayException(404, "model_not_found", "model " + ctx.model() + " does not exist"));
        ctx.resolvedModel(canonical);
        chain.next(ctx);
    }
}
