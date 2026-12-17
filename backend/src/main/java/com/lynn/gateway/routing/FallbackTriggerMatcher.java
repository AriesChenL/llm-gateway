package com.lynn.gateway.routing;

import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.domain.FallbackPolicy;
import java.util.List;

/**
 * 根据自定义降级路径的触发条件判定某次上游失败是否应继续尝试下一候选节点。
 */
public final class FallbackTriggerMatcher {

    private FallbackTriggerMatcher() {}

    /** 判断网络/连接/超时/断流类 IO 故障是否触发降级。 */
    public static boolean shouldFallbackOnIoFailure(FallbackPolicy.FallbackTriggers triggers,
                                                    CallOutcome.Failure failure) {
        if (triggers == null || FallbackPolicy.ERROR_MODE_DEFAULT.equals(triggers.resolvedErrorMode())) {
            return true;
        }
        List<String> allowed = triggers.resolvedErrorTypes();
        if (failure == CallOutcome.Failure.TIMEOUT) {
            return allowed.contains(FallbackPolicy.ERR_TIMEOUT);
        }
        return allowed.contains(FallbackPolicy.ERR_NETWORK);
    }

    /**
     * 判断上游非 2xx HTTP 响应是否触发降级。
     *
     * @param triggers        当前步骤生效的触发条件（null 表示默认逻辑）
     * @param status          上游 HTTP 状态码
     * @param trippedByRule   本次响应是否命中自定义熔断规则或触发熔断
     * @param defaultFailover 现有全局故障转移与熔断判定结果
     */
    public static boolean shouldFallbackOnHttpError(FallbackPolicy.FallbackTriggers triggers,
                                                    int status,
                                                    boolean trippedByRule,
                                                    boolean defaultFailover) {
        if (triggers == null) {
            return defaultFailover;
        }
        List<String> allowed = triggers.resolvedErrorTypes();
        if (FallbackPolicy.ERROR_MODE_DEFAULT.equals(triggers.resolvedErrorMode())) {
            if (defaultFailover) return true;
            return isOtherClientError(status) && allowed.contains(FallbackPolicy.ERR_CLIENT_ERROR);
        }

        if (trippedByRule && allowed.contains(FallbackPolicy.ERR_BREAKER_RULE)) {
            return true;
        }
        if (status == 429 && allowed.contains(FallbackPolicy.ERR_RATE_LIMIT)) {
            return true;
        }
        if (status >= 500 && allowed.contains(FallbackPolicy.ERR_SERVER_ERROR)) {
            return true;
        }
        if ((status == 401 || status == 403) && allowed.contains(FallbackPolicy.ERR_AUTH_ERROR)) {
            return true;
        }
        return isOtherClientError(status) && allowed.contains(FallbackPolicy.ERR_CLIENT_ERROR);
    }

    private static boolean isOtherClientError(int status) {
        return status >= 400 && status < 500 && status != 401 && status != 403 && status != 429;
    }
}
