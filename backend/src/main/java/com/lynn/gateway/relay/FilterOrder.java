package com.lynn.gateway.relay;

/** 内置过滤器的执行顺序；数值之间留了空档，方便插入新的过滤器。 */
public final class FilterOrder {
    public static final int AUTH = 100;
    public static final int PARSE = 200;
    public static final int QUOTA = 300;
    public static final int FORWARD = 1000;

    private FilterOrder() {}
}
