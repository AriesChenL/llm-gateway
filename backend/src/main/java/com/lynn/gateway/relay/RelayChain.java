package com.lynn.gateway.relay;

import java.io.IOException;
import java.util.List;

/** 为一次请求依次执行各个过滤器。 */
public final class RelayChain {
    private final List<RelayFilter> filters;
    private int position;

    RelayChain(List<RelayFilter> filters) {
        this.filters = filters;
    }

    public void next(RelayContext ctx) throws IOException {
        if (position < filters.size()) filters.get(position++).apply(ctx, this);
    }
}
