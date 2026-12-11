package com.lynn.gateway.relay;

/** 内置过滤器的执行顺序；数值之间留了空档，方便插入新的过滤器。 */
public final class FilterOrder {
    public static final int AUTH = 100;
    public static final int PARSE = 200;
    /** 放在解析之后：知道了模型，被限流的请求也能记进 trace。 */
    public static final int RATE_LIMIT = 250;
    public static final int QUOTA = 300;
    public static final int FORWARD = 1000;

    private FilterOrder() {}
}
