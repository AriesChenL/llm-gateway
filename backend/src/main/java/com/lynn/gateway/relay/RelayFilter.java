package com.lynn.gateway.relay;

import java.io.IOException;

/**
 * 转发请求处理中的一个环节（责任链模式）。过滤器做完自己的事后调用 {@code chain.next(ctx)}，
 * 或者抛出 GatewayException、自己写响应来结束请求。
 * 过滤器是用 {@code @Order} 排序的 Spring bean；新增环节（限流、内容审核等）只需新增一个 bean，不用改其他过滤器。
 */
public interface RelayFilter {
    void apply(RelayContext ctx, RelayChain chain) throws IOException;
}
