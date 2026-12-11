package com.lynn.gateway.breaker;

import java.util.Optional;

/**
 * 熔断规则（扩展点）。每次调用上游之后，{@link ChannelHealth} 把这次的结果和该渠道最近的调用历史交给
 * 所有规则判断；任一规则返回 {@link Trip} 就立即熔断该渠道，多条命中时取最长的熔断时长。
 *
 * <p>新增规则：实现本接口并注册成 Spring bean 即可，不需要改动其他代码。规则应当无状态，
 * 需要统计历史时用 {@link CallHistory}。按错误率熔断是熔断器自带的基础规则，不需要再写成 BreakerRule。
 */
public interface BreakerRule {

    /** 规则名，用于日志和展示。 */
    String name();

    /** @return 需要熔断时返回熔断时长和原因，否则返回 empty */
    Optional<Trip> evaluate(CallOutcome outcome, CallHistory history);
}
