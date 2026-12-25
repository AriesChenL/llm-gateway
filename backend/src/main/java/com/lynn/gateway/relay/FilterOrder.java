package com.lynn.gateway.relay;

/** 内置过滤器的执行顺序；数值之间留了空档，方便插入新的过滤器。 */
public final class FilterOrder {
    public static final int AUTH = 100;
    public static final int PARSE = 200;
    /** 放在模型解析之前：拿不存在的模型名反复试探也要占用限流额度。 */
    public static final int RATE_LIMIT = 205;
    /** 别名换成统一名，之后的环节都只看统一名。 */
    public static final int MODEL = 210;
    public static final int QUOTA = 300;
    public static final int FORWARD = 1000;

    private FilterOrder() {}
}
