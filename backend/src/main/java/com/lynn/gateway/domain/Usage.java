package com.lynn.gateway.domain;

/**
 * 上游返回的 token 用量，已统一成各协议通用的口径。
 * {@code input} 不含缓存读写。设计成可变对象，因为流式响应会分几次报告用量。
 */
public class Usage {
    public long input;
    public long output;
    public long cacheRead;
    public long cacheWrite;
}
