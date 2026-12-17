package com.lynn.gateway.domain;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import java.util.Set;

/**
 * 模型的自定义降级路径策略（以 JSONB 存于 {@code models.fallback_policy}，为 {@code null} 或未启用时沿用默认路由与旧降级链）。
 *
 * <p>支持在单条路径内自由混排两类节点：
 * <ul>
 *   <li>指定渠道 + 模型节点（{@code channelId != null}）：精确路由到指定渠道上的指定对外模型</li>
 *   <li>模型自动路由节点（{@code channelId == null}）：按健康分层、优先级与加权会话亲和自动遍历该模型的已启用渠道</li>
 * </ul>
 * 每一步可独立选择是否忽略熔断强制尝试，以及沿用路径级或覆写单步降级触发条件（含错误类型过滤、空响应、拒答/安全拦截）。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FallbackPolicy(
        boolean enabled,
        FallbackTriggers defaultTriggers,
        List<Step> steps,
        Boolean sanitizeOnFallback) {

    public FallbackPolicy(boolean enabled, FallbackTriggers defaultTriggers, List<Step> steps) {
        this(enabled, defaultTriggers, steps, Boolean.TRUE);
    }

    public static final int MAX_STEPS = 16;
    public static final int MAX_REFUSAL_KEYWORDS = 32;
    public static final int MAX_KEYWORD_LENGTH = 120;

    public static final String ERROR_MODE_DEFAULT = "default";
    public static final String ERROR_MODE_CUSTOM = "custom";

    public static final String ERR_TIMEOUT = "timeout";
    public static final String ERR_NETWORK = "network";
    public static final String ERR_RATE_LIMIT = "rate_limit";
    public static final String ERR_SERVER_ERROR = "server_error";
    public static final String ERR_AUTH_ERROR = "auth_error";
    public static final String ERR_CLIENT_ERROR = "client_error";
    public static final String ERR_BREAKER_RULE = "breaker_rule";

    public static final Set<String> VALID_ERROR_TYPES = Set.of(
            ERR_TIMEOUT,
            ERR_NETWORK,
            ERR_RATE_LIMIT,
            ERR_SERVER_ERROR,
            ERR_AUTH_ERROR,
            ERR_CLIENT_ERROR,
            ERR_BREAKER_RULE);

    /** 单个降级路径步骤：既可指定具体渠道 + 模型，也可仅指定模型由路由自动选渠道。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Step(
            String model,
            Long channelId,
            boolean ignoreBreaker,
            FallbackTriggers triggers) {

        /** 是否精确指定了目标渠道（方法名避免以 is/get 开头，防止 Jackson 误序列化）。 */
        public boolean pinnedChannel() {
            return channelId != null;
        }
    }

    /**
     * 降级触发条件：
     * <ul>
     *   <li>{@code errorMode = "default"}：复用现有全局故障转移与熔断规则（网络/超时/401/403/429/5xx/自定义熔断规则）；
     *       若 {@code errorTypes} 中额外包含 {@code client_error}，则 400/404/422 等上游 4xx 也触发降级。</li>
     *   <li>{@code errorMode = "custom"}：仅在错误命中 {@code errorTypes} 列表时触发降级。</li>
     *   <li>{@code onEmptyResponse}：HTTP 200 但响应无实质文本且无工具调用时触发降级。</li>
     *   <li>{@code onRefusal}：命中协议级拒答/安全审查标志（{@code content_filter}/{@code refusal}/{@code SAFETY}）
     *       或命中 {@code refusalKeywords} 自定义关键词时触发降级。</li>
     * </ul>
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FallbackTriggers(
            String errorMode,
            List<String> errorTypes,
            boolean onEmptyResponse,
            boolean onRefusal,
            List<String> refusalKeywords) {

        public static FallbackTriggers defaults() {
            return new FallbackTriggers(ERROR_MODE_DEFAULT, List.of(), false, false, List.of());
        }

        public String resolvedErrorMode() {
            return ERROR_MODE_CUSTOM.equalsIgnoreCase(errorMode) ? ERROR_MODE_CUSTOM : ERROR_MODE_DEFAULT;
        }

        public List<String> resolvedErrorTypes() {
            return errorTypes == null ? List.of() : errorTypes;
        }

        public List<String> resolvedRefusalKeywords() {
            return refusalKeywords == null ? List.of() : refusalKeywords;
        }

        /** 是否需要对 HTTP 200 响应内容做空响应或拒答检查。 */
        public boolean needsResponseInspection() {
            return onEmptyResponse || onRefusal;
        }
    }

    /** 是否已启用且包含有效步骤（方法名避免 is/get 前缀）。 */
    public boolean active() {
        return enabled && steps != null && !steps.isEmpty();
    }

    public List<Step> resolvedSteps() {
        return steps == null ? List.of() : steps;
    }

    public FallbackTriggers resolvedDefaultTriggers() {
        return defaultTriggers == null ? FallbackTriggers.defaults() : defaultTriggers;
    }

    /** 是否在切渠道或跨模型降级时自动清洗不兼容思考签名与模型专有参数（未显式关闭时默认开启）。 */
    public boolean shouldSanitizeOnFallback() {
        return sanitizeOnFallback == null || sanitizeOnFallback;
    }

    /** 计算指定步骤生效的触发条件（单步覆写优先，否则沿用路径级默认配置）。 */
    public FallbackTriggers effectiveTriggers(Step step) {
        if (step != null && step.triggers() != null) {
            return step.triggers();
        }
        return resolvedDefaultTriggers();
    }
}
