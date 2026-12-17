package com.lynn.gateway.relay;

/**
 * 当响应内容（空响应或模型拒答/安全拦截）在响应头提交前命中降级条件时抛出，
 * 供 {@link com.lynn.gateway.relay.filter.ForwardFilter} 与 Playground 无缝切换至下一个候选节点。
 */
public class ResponseFallbackTriggeredException extends RuntimeException {
    private final String fallbackReasonCode;
    private final String detail;

    public ResponseFallbackTriggeredException(String fallbackReasonCode, String detail) {
        super(detail);
        this.fallbackReasonCode = fallbackReasonCode;
        this.detail = detail;
    }

    /** 写入 Trace 的降级原因码（{@code empty_response_fallback} / {@code refusal_fallback}）。 */
    public String fallbackReasonCode() {
        return fallbackReasonCode;
    }

    /** 写入 Attempt.error 的可读原因说明。 */
    public String detail() {
        return detail;
    }
}
