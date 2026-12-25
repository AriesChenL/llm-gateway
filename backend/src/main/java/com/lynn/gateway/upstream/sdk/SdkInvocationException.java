package com.lynn.gateway.upstream.sdk;

import com.lynn.gateway.breaker.CallOutcome;
import java.time.Duration;

/**
 * 厂商官方 SDK 调用上游失败时的统一异常载体，把各家 SDK 各自的异常（HTTP 状态码、错误体、
 * {@code Retry-After} 与连接/超时故障类型）统一映射给网关熔断器、容灾切换与 Trace 记录。
 */
public class SdkInvocationException extends Exception {
    private final int statusCode;
    private final CallOutcome.Failure failure;
    private final String errorBody;
    private final Duration retryAfter;

    private SdkInvocationException(int statusCode, CallOutcome.Failure failure,
                                   String errorBody, Duration retryAfter, Throwable cause) {
        super(errorBody != null && !errorBody.isBlank() ? errorBody : (cause != null ? cause.toString() : "SDK error"), cause);
        this.statusCode = statusCode;
        this.failure = failure;
        this.errorBody = errorBody == null ? "" : errorBody;
        this.retryAfter = retryAfter;
    }

    public static SdkInvocationException httpStatus(int statusCode, String errorBody, Duration retryAfter, Throwable cause) {
        return new SdkInvocationException(statusCode, null, errorBody, retryAfter, cause);
    }

    public static SdkInvocationException networkFailure(CallOutcome.Failure failure, String message, Throwable cause) {
        return new SdkInvocationException(0, failure, message, null, cause);
    }

    /** 上游在 200 流里报错，或没给结束标记就断开；内容不完整，不能当成正常结束。 */
    public static SdkInvocationException brokenStream(String message) {
        return networkFailure(CallOutcome.Failure.STREAM_BROKEN, message, null);
    }

    /** 将非 HTTP 状态的运行时/IO 异常统一归类为超时或连接故障。 */
    public static SdkInvocationException fromNetworkError(Throwable cause) {
        CallOutcome.Failure failure = SdkJsonBridge.isTimeout(cause)
                ? CallOutcome.Failure.TIMEOUT : CallOutcome.Failure.CONNECT;
        return networkFailure(failure, cause.toString(), cause);
    }

    public int statusCode() {
        return statusCode;
    }

    public CallOutcome.Failure failure() {
        return failure;
    }

    public String errorBody() {
        return errorBody;
    }

    public Duration retryAfter() {
        return retryAfter;
    }

    public boolean isHttpError() {
        return statusCode >= 400;
    }
}
