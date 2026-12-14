package com.lynn.gateway.relay;

/** 网关转发操作类型：区分对话补全与文本向量化请求，复用统一鉴权、限流、路由、熔断与计费主链路。 */
public enum RelayOperation {
    CHAT,
    EMBEDDING
}
