package com.lynn.gateway.breaker;

import java.time.Duration;
import java.time.Instant;

/**
 * 一次对上游渠道调用的结果，交给熔断器和各条 {@link BreakerRule} 判断。
 *
 * @param status     上游 HTTP 状态码；没拿到响应时为 0
 * @param errorBody  上游错误响应体的前 2KB，成功时为 null
 * @param retryAfter 上游 Retry-After 头要求的等待时间，没有时为 null
 * @param elapsed    从发出请求到拿到结果的耗时
 * @param failure    没拿到完整响应的原因，拿到了则为 {@link Failure#NONE}
 */
public record CallOutcome(long channelId, Instant at, int status, String errorBody, Duration retryAfter,
                          Duration elapsed, Failure failure) {

    public enum Failure {
        /** 拿到了上游的完整响应。 */
        NONE,
        /** 连不上上游。 */
        CONNECT,
        /** 等待上游超时。 */
        TIMEOUT,
        /** 流式响应中途被上游断开。 */
        STREAM_BROKEN
    }

    /**
     * 是否算作渠道自身的故障：连接失败、超时、断流，以及 401/403（渠道 Key 有问题）、402（渠道账号欠费）、429、5xx。
     * 400、404 这类是调用方请求的问题，不算渠道故障。
     */
    public boolean channelFault() {
        return failure != Failure.NONE || status == 401 || status == 402 || status == 403 || status == 429 || status >= 500;
    }

    public static CallOutcome response(long channelId, int status, String errorBody, Duration retryAfter,
                                       Duration elapsed) {
        return new CallOutcome(channelId, Instant.now(), status, errorBody, retryAfter, elapsed, Failure.NONE);
    }

    public static CallOutcome failed(long channelId, Failure failure, String error, Duration elapsed) {
        return new CallOutcome(channelId, Instant.now(), 0, error, null, elapsed, failure);
    }
}
