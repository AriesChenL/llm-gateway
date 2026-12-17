package com.lynn.gateway.routing;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.FallbackPolicy;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 自定义降级路径策略校验与规范化：保证步骤引用的模型、渠道部署、错误类型与关键词全部合法且无冗余重复。
 */
public final class FallbackPolicyValidator {

    private FallbackPolicyValidator() {}

    /** 渠道摘要快照，供校验步骤中显式指定的 channelId 是否存在及是否部署对应模型。 */
    public record ChannelInfo(long id, String name, Map<String, String> deployments) {}

    /**
     * 校验并规范化降级策略。
     *
     * @param policy       待校验策略（{@code null} 直接返回 {@code null}）
     * @param modelExists  判断对外模型名是否存在于目录（允许包含本次正在新建的模型自身）
     * @param channelLookup 按渠道 ID 查找渠道信息（不存在返回 {@code null}）
     */
    public static FallbackPolicy validateAndNormalize(
            FallbackPolicy policy,
            Predicate<String> modelExists,
            Function<Long, ChannelInfo> channelLookup) {
        if (policy == null) return null;

        FallbackPolicy.FallbackTriggers defaultTriggers = normalizeTriggers(policy.defaultTriggers(), "默认触发条件");
        List<FallbackPolicy.Step> rawSteps = policy.steps() == null ? List.of() : policy.steps();

        if (rawSteps.size() > FallbackPolicy.MAX_STEPS) {
            throw GatewayException.badRequest("自定义降级路径最多支持 " + FallbackPolicy.MAX_STEPS + " 个步骤");
        }
        if (policy.enabled() && rawSteps.isEmpty()) {
            throw GatewayException.badRequest("启用自定义降级路径时至少需要配置 1 个步骤");
        }

        List<FallbackPolicy.Step> normalizedSteps = new ArrayList<>(rawSteps.size());
        Set<String> seenKeys = new LinkedHashSet<>();

        for (int i = 0; i < rawSteps.size(); i++) {
            FallbackPolicy.Step raw = rawSteps.get(i);
            String stepLabel = "第 " + (i + 1) + " 步";
            if (raw == null || raw.model() == null || raw.model().isBlank()) {
                throw GatewayException.badRequest(stepLabel + "必须指定目标对外模型");
            }
            String targetModel = raw.model().trim();
            if (!modelExists.test(targetModel)) {
                throw GatewayException.badRequest(stepLabel + "引用的模型不在目录中：" + targetModel);
            }

            Long channelId = raw.channelId();
            if (channelId != null) {
                if (channelId <= 0) {
                    throw GatewayException.badRequest(stepLabel + "的渠道 ID 无效：" + channelId);
                }
                ChannelInfo channel = channelLookup.apply(channelId);
                if (channel == null) {
                    throw GatewayException.badRequest(stepLabel + "引用的渠道不存在：#" + channelId);
                }
                if (channel.deployments() == null || !channel.deployments().containsKey(targetModel)) {
                    throw GatewayException.badRequest(
                            stepLabel + "中渠道「" + channel.name() + "」未部署模型 " + targetModel);
                }
            }

            String dedupKey = targetModel + "\n" + (channelId == null ? "*" : channelId);
            if (!seenKeys.add(dedupKey)) {
                throw GatewayException.badRequest(stepLabel + "与其他步骤重复（相同模型与渠道配置）");
            }

            FallbackPolicy.FallbackTriggers stepTriggers = raw.triggers() == null
                    ? null
                    : normalizeTriggers(raw.triggers(), stepLabel + "触发条件");
            normalizedSteps.add(new FallbackPolicy.Step(targetModel, channelId, raw.ignoreBreaker(), stepTriggers));
        }

        // 未启用且无步骤、无自定义触发条件时直接存 null，保持数据库干净
        if (!policy.enabled()
                && normalizedSteps.isEmpty()
                && isAllDefault(defaultTriggers)
                && policy.shouldSanitizeOnFallback()) {
            return null;
        }

        return new FallbackPolicy(
                policy.enabled(),
                defaultTriggers,
                List.copyOf(normalizedSteps),
                policy.shouldSanitizeOnFallback());
    }

    private static FallbackPolicy.FallbackTriggers normalizeTriggers(
            FallbackPolicy.FallbackTriggers raw, String label) {
        if (raw == null) return FallbackPolicy.FallbackTriggers.defaults();

        String rawMode = raw.errorMode() == null || raw.errorMode().isBlank()
                ? FallbackPolicy.ERROR_MODE_DEFAULT
                : raw.errorMode().trim().toLowerCase(Locale.ROOT);
        if (!FallbackPolicy.ERROR_MODE_DEFAULT.equals(rawMode)
                && !FallbackPolicy.ERROR_MODE_CUSTOM.equals(rawMode)) {
            throw GatewayException.badRequest(label + "的错误模式无效：" + raw.errorMode());
        }

        Set<String> normalizedErrors = new LinkedHashSet<>();
        if (raw.errorTypes() != null) {
            for (String item : raw.errorTypes()) {
                if (item == null || item.isBlank()) continue;
                String code = item.trim().toLowerCase(Locale.ROOT);
                if (!FallbackPolicy.VALID_ERROR_TYPES.contains(code)) {
                    throw GatewayException.badRequest(label + "包含不支持的错误类型：" + item);
                }
                normalizedErrors.add(code);
            }
        }

        if (FallbackPolicy.ERROR_MODE_CUSTOM.equals(rawMode)
                && normalizedErrors.isEmpty()
                && !raw.onEmptyResponse()
                && !raw.onRefusal()) {
            throw GatewayException.badRequest(label + "在自定义错误模式下至少需要勾选一种错误或响应降级条件");
        }

        Set<String> normalizedKeywords = new LinkedHashSet<>();
        if (raw.refusalKeywords() != null) {
            for (String kw : raw.refusalKeywords()) {
                if (kw == null) continue;
                String trimmed = kw.trim();
                if (trimmed.isEmpty()) continue;
                if (trimmed.length() > FallbackPolicy.MAX_KEYWORD_LENGTH) {
                    throw GatewayException.badRequest(
                            label + "的拒答关键词长度不能超过 " + FallbackPolicy.MAX_KEYWORD_LENGTH + " 个字符");
                }
                normalizedKeywords.add(trimmed);
            }
        }
        if (normalizedKeywords.size() > FallbackPolicy.MAX_REFUSAL_KEYWORDS) {
            throw GatewayException.badRequest(
                    label + "的拒答关键词最多支持 " + FallbackPolicy.MAX_REFUSAL_KEYWORDS + " 条");
        }

        return new FallbackPolicy.FallbackTriggers(
                rawMode,
                List.copyOf(normalizedErrors),
                raw.onEmptyResponse(),
                raw.onRefusal(),
                List.copyOf(normalizedKeywords));
    }

    private static boolean isAllDefault(FallbackPolicy.FallbackTriggers t) {
        return FallbackPolicy.ERROR_MODE_DEFAULT.equals(t.resolvedErrorMode())
                && t.resolvedErrorTypes().isEmpty()
                && !t.onEmptyResponse()
                && !t.onRefusal()
                && t.resolvedRefusalKeywords().isEmpty();
    }
}
