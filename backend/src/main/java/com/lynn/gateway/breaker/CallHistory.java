package com.lynn.gateway.breaker;

import java.util.List;

/** 某个渠道最近的调用结果，供需要看历史的规则使用（例如「1 分钟内连续 3 次超时」）。 */
public interface CallHistory {

    /** 按时间从旧到新排列，包含刚刚这一次；条数上限由 {@code gateway.breaker.history-size} 决定。 */
    List<CallOutcome> recent();
}
