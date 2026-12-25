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
    /** cacheWrite 中按 1 小时保留的部分（仅 Anthropic），单价高于默认的 5 分钟档。 */
    public long cacheWrite1h;

    /** 换渠道重试前清掉上一个渠道已报告的用量。 */
    public void clear() {
        input = output = cacheRead = cacheWrite = cacheWrite1h = 0;
    }

    public long totalInput() {
        return Math.max(0, input) + Math.max(0, cacheRead) + Math.max(0, cacheWrite);
    }
}
