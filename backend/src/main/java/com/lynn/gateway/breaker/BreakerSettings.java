package com.lynn.gateway.breaker;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 熔断配置的一份快照：后台保存过就是数据库里的值，否则是 {@link BreakerProperties} 的默认值。
 *
 * @param errorRate      按错误率熔断（熔断器自带的基础规则）
 * @param authFailure    上游返回 401/403 时熔断
 * @param quotaExhausted 上游账号额度用完时熔断
 * @param retryAfter     上游给了 Retry-After 时照它冷却；时长是上限
 * @param customRules    后台添加的「状态码 / 错误关键词 → 熔断多久」规则
 * @param slowRouting    软降级感知路由配置（TTFT 慢渠道自动降权）
 */
public record BreakerSettings(ErrorRate errorRate, Toggle authFailure, Toggle quotaExhausted, Toggle retryAfter,
                              List<CustomRule> customRules, SlowRouting slowRouting) {

    public BreakerSettings {
        customRules = List.copyOf(customRules);
        slowRouting = slowRouting == null ? SlowRouting.defaults() : slowRouting;
    }

    public BreakerSettings(ErrorRate errorRate, Toggle authFailure, Toggle quotaExhausted, Toggle retryAfter,
                           List<CustomRule> customRules) {
        this(errorRate, authFailure, quotaExhausted, retryAfter, customRules, SlowRouting.defaults());
    }

    /**
     * 软降级感知路由配置：最近 {@code windowSize} 次调用（至少 {@code minimumCalls} 次）的 P90 首字耗时
     * 达到 {@code ttftThresholdMs} 时，将该渠道自动降权 {@code degradeDuration}（排在健康渠道之后，不直接熔断）。
     */
    public record SlowRouting(boolean enabled, int ttftThresholdMs, int windowSize, int minimumCalls,
                              Duration degradeDuration) {
        public static SlowRouting defaults() {
            return new SlowRouting(true, 5000, 20, 5, Duration.ofSeconds(120));
        }
    }

    /**
     * @param windowSize           按最近多少次调用统计错误率
     * @param minimumCalls         至少多少次调用才开始判断
     * @param failureRateThreshold 错误率达到多少（百分比）就熔断
     * @param openDuration         熔断多久后放请求试探
     * @param halfOpenCalls        试探时放多少个请求
     */
    public record ErrorRate(int windowSize, int minimumCalls, float failureRateThreshold, Duration openDuration,
                            int halfOpenCalls) {}

    public record Toggle(boolean enabled, Duration openDuration) {}

    /**
     * 后台添加的规则。状态码和关键词至少填一个；都填时要同时满足。
     *
     * @param statusCodes 上游 HTTP 状态码，空表示不看状态码
     * @param keyword     上游错误内容里包含这个词（不区分大小写），null 表示不看内容
     */
    public record CustomRule(long id, String name, Set<Integer> statusCodes, String keyword, Duration openDuration,
                             boolean enabled) {

        public CustomRule {
            statusCodes = Set.copyOf(statusCodes);
        }

        public boolean matches(CallOutcome outcome) {
            if (!enabled) return false;
            if (outcome.status() < 400 && outcome.failure() == CallOutcome.Failure.NONE) return false;
            if (!statusCodes.isEmpty() && !statusCodes.contains(outcome.status())) return false;
            if (keyword == null) return true;
            String body = outcome.errorBody();
            return body != null && body.toLowerCase(Locale.ROOT).contains(keyword.toLowerCase(Locale.ROOT));
        }
    }
}
