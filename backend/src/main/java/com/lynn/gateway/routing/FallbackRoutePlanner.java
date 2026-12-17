package com.lynn.gateway.routing;

import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.domain.ModelPrice;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 统一的候选路由与降级路径展开器（供生产转发 {@code ForwardFilter} 与管理端 {@code PlaygroundService} 共用）：
 * <ul>
 *   <li>当模型启用了自定义 {@link FallbackPolicy} 时，按步骤有序展开「指定渠道 + 模型」与「模型自动选渠道」混合节点，
 *       自动跳过跨步骤重复的 {@code (channelId, model)} 组合。</li>
 *   <li>未配置或未启用自定义策略时，完全兼容既有逻辑：先遍历主模型全部渠道，再按旧 {@code fallbackModels} 链依次跨模型降级。</li>
 * </ul>
 */
@Component
public class FallbackRoutePlanner {
    private final RelayCatalog catalog;
    private final ChannelSelector selector;

    public FallbackRoutePlanner(RelayCatalog catalog, ChannelSelector selector) {
        this.catalog = catalog;
        this.selector = selector;
    }

    /** 一次路由计划展开后的结果。 */
    public record Plan(
            boolean customPolicy,
            boolean multiModel,
            boolean anyChannelConfigured,
            boolean sanitizeOnFallback,
            List<StepExecution> executions) {

        public Plan(boolean customPolicy, boolean multiModel, boolean anyChannelConfigured,
                    List<StepExecution> executions) {
            this(customPolicy, multiModel, anyChannelConfigured, true, executions);
        }

        /** 返回指定位置之后是否还有可尝试的候选渠道（用于决定是否对最后一步关闭空响应/拒答拦截）。 */
        public boolean hasMoreExecutableCandidates(int currentIndex) {
            for (int i = currentIndex + 1; i < executions.size(); i++) {
                if (executions.get(i).channel() != null) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * 单次待执行的候选节点；当指定渠道已停用或未部署目标模型时，{@code channel} 为 {@code null}，
     * 仅保留 {@code unavailableChannelId} 与 {@code unavailableReason} 用于 Trace 记录诊断。
     */
    public record StepExecution(
            String candidateModel,
            ModelPrice candidatePrice,
            boolean isFallbackModel,
            Channel channel,
            boolean ignoreBreaker,
            FallbackPolicy.FallbackTriggers triggers,
            Long unavailableChannelId,
            String unavailableReason) {}

    /**
     * 为一次请求构建完整的有序候选执行序列。
     *
     * @param primaryModel         解析后的主对外模型名
     * @param affinityOwner        会话亲和键前缀（如 API Key ID 或 Playground 会话标识）
     * @param convPrefix           会话前缀（用于保持同会话 Prompt Cache 亲和）
     * @param requireFallbackPrice 是否要求跨模型降级目标已配置定价（生产转发必须为 true，Playground 可放宽为 false）
     */
    public Plan plan(String primaryModel, String affinityOwner, String convPrefix, boolean requireFallbackPrice) {
        Optional<FallbackPolicy> policyOpt = catalog.fallbackPolicy(primaryModel);
        if (policyOpt.isPresent() && policyOpt.get().active()) {
            return planCustomPolicy(primaryModel, policyOpt.get(), affinityOwner, convPrefix, requireFallbackPrice);
        }
        return planLegacyChain(primaryModel, affinityOwner, convPrefix, requireFallbackPrice);
    }

    private Plan planCustomPolicy(String primaryModel,
                                  FallbackPolicy policy,
                                  String affinityOwner,
                                  String convPrefix,
                                  boolean requireFallbackPrice) {
        List<StepExecution> executions = new ArrayList<>();
        Set<String> scheduledChannelModels = new HashSet<>();
        Set<String> distinctModels = new HashSet<>();
        boolean anyChannelConfigured = false;

        for (FallbackPolicy.Step step : policy.resolvedSteps()) {
            String candidateModel = step.model();
            boolean isFallbackModel = !candidateModel.equals(primaryModel);
            ModelPrice candidatePrice = null;
            if (isFallbackModel) {
                Optional<ModelPrice> priceOpt = catalog.price(candidateModel);
                if (priceOpt.isEmpty() && requireFallbackPrice) {
                    continue;
                }
                candidatePrice = priceOpt.orElse(null);
            }

            FallbackPolicy.FallbackTriggers triggers = policy.effectiveTriggers(step);
            List<Channel> serving = catalog.servingChannels(candidateModel);

            if (step.pinnedChannel()) {
                long pinnedId = step.channelId();
                Optional<Channel> matched = serving.stream().filter(c -> c.id() == pinnedId).findFirst();
                if (matched.isEmpty()) {
                    executions.add(new StepExecution(
                            candidateModel, candidatePrice, isFallbackModel,
                            null, step.ignoreBreaker(), triggers,
                            pinnedId, "指定渠道已停用或未部署模型 " + candidateModel));
                    distinctModels.add(candidateModel);
                    continue;
                }
                Channel ch = matched.get();
                anyChannelConfigured = true;
                distinctModels.add(candidateModel);
                scheduledChannelModels.add(channelModelKey(ch.id(), candidateModel));
                executions.add(new StepExecution(
                        candidateModel, candidatePrice, isFallbackModel,
                        ch, step.ignoreBreaker(), triggers, null, null));
            } else {
                if (serving.isEmpty()) continue;
                anyChannelConfigured = true;
                String affinityKey = affinityOwner + "\n" + candidateModel + "\n" + convPrefix;
                List<Channel> ordered = selector.order(serving, affinityKey);
                for (Channel ch : ordered) {
                    if (!scheduledChannelModels.add(channelModelKey(ch.id(), candidateModel))) {
                        continue;
                    }
                    distinctModels.add(candidateModel);
                    executions.add(new StepExecution(
                            candidateModel, candidatePrice, isFallbackModel,
                            ch, step.ignoreBreaker(), triggers, null, null));
                }
            }
        }

        boolean multiModel = distinctModels.size() > 1
                || distinctModels.stream().anyMatch(m -> !m.equals(primaryModel));
        return new Plan(true, multiModel, anyChannelConfigured, policy.shouldSanitizeOnFallback(), List.copyOf(executions));
    }

    private Plan planLegacyChain(String primaryModel,
                                 String affinityOwner,
                                 String convPrefix,
                                 boolean requireFallbackPrice) {
        List<String> modelChain = catalog.resolveFallbackChain(primaryModel);
        if (modelChain.isEmpty()) modelChain = List.of(primaryModel);

        List<StepExecution> executions = new ArrayList<>();
        boolean anyChannelConfigured = false;

        for (String candidateModel : modelChain) {
            boolean isFallbackModel = !candidateModel.equals(primaryModel);
            ModelPrice candidatePrice = null;
            if (isFallbackModel) {
                Optional<ModelPrice> priceOpt = catalog.price(candidateModel);
                if (priceOpt.isEmpty() && requireFallbackPrice) {
                    continue;
                }
                candidatePrice = priceOpt.orElse(null);
            }

            String affinityKey = affinityOwner + "\n" + candidateModel + "\n" + convPrefix;
            List<Channel> ordered = selector.order(catalog.servingChannels(candidateModel), affinityKey);
            if (ordered.isEmpty()) continue;
            anyChannelConfigured = true;
            for (Channel ch : ordered) {
                executions.add(new StepExecution(
                        candidateModel, candidatePrice, isFallbackModel,
                        ch, false, FallbackPolicy.FallbackTriggers.defaults(), null, null));
            }
        }

        boolean multiModel = modelChain.size() > 1;
        return new Plan(false, multiModel, anyChannelConfigured, List.copyOf(executions));
    }

    private static String channelModelKey(long channelId, String model) {
        return channelId + "\n" + model;
    }
}
