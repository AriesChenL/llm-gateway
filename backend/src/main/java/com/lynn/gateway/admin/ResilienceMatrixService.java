package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ResilienceMatrixView;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.ChannelHealthStatus;
import com.lynn.gateway.domain.ChannelSummary;
import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.entity.ModelEntity;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelRepository;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 模型 × 渠道容灾矩阵计算服务：
 * 综合渠道启用状态、熔断状态（单机或 Redis 集群共享）、TTFT 软降级状态与跨模型降级链，
 * 自动对每个对外模型做四级风险定级（{@code unavailable} / {@code degraded} / {@code single_point} / {@code healthy}）。
 */
@Service
public class ResilienceMatrixService {
    private final ModelRepository models;
    private final ChannelRepository channels;
    private final ChannelHealth health;

    public ResilienceMatrixService(ModelRepository models, ChannelRepository channels, ChannelHealth health) {
        this.models = models;
        this.channels = channels;
        this.health = health;
    }

    @Transactional(readOnly = true)
    public ResilienceMatrixView build() {
        List<ChannelEntity> channelEntities = channels.findAllByOrderByPriorityDescIdAsc();
        List<ModelEntity> modelEntities = models.findAllByOrderByNameAsc();

        Map<Long, ChannelHealthStatus> healthById = new LinkedHashMap<>();
        List<ResilienceMatrixView.ChannelColumn> columns = new ArrayList<>(channelEntities.size());
        int enabledChannels = 0;
        int openBreakerChannels = 0;
        int slowDegradedChannels = 0;

        for (ChannelEntity c : channelEntities) {
            ChannelSummary summary = c.toSummary();
            ChannelHealthStatus st = health.status(summary.id());
            healthById.put(summary.id(), st);
            if (summary.enabled()) {
                enabledChannels++;
                if ("OPEN".equals(st.state())) openBreakerChannels++;
                if (st.degraded()) slowDegradedChannels++;
            }
            columns.add(new ResilienceMatrixView.ChannelColumn(
                    summary.id(),
                    summary.name(),
                    summary.protocol(),
                    summary.priority(),
                    summary.weight(),
                    summary.enabled(),
                    st.state(),
                    st.degraded(),
                    st.p90TtftMs(),
                    st.openUntil(),
                    st.degradedUntil(),
                    st.reason(),
                    summary.deployments().size()));
        }

        List<ResilienceMatrixView.ModelRow> rows = new ArrayList<>(modelEntities.size());
        int healthyModels = 0;
        int singlePointModels = 0;
        int degradedModels = 0;
        int unavailableModels = 0;

        for (ModelEntity m : modelEntities) {
            String modelName = m.getName();
            Map<Long, ResilienceMatrixView.Cell> cells = new LinkedHashMap<>();
            int healthyCount = 0;
            int degradedCount = 0;
            int totalServing = 0;

            for (ChannelEntity c : channelEntities) {
                String upstreamModel = c.getDeployments().get(modelName);
                if (upstreamModel == null) continue;
                totalServing++;
                ChannelHealthStatus st = healthById.get(c.getId());
                String cellStatus = classifyCellStatus(c.isEnabled(), st);
                if ("healthy".equals(cellStatus)) healthyCount++;
                else if ("degraded".equals(cellStatus) || "half_open".equals(cellStatus)) degradedCount++;
                cells.put(c.getId(), new ResilienceMatrixView.Cell(
                        upstreamModel, cellStatus, st.p90TtftMs(), st.reason()));
            }

            List<String> fallbacks = m.getFallbackModels();
            FallbackPolicy policy = m.getFallbackPolicy();
            boolean hasFallbackRedundancy = !fallbacks.isEmpty() || hasCustomFallbackRedundancy(policy, modelName);
            String riskLevel;
            if (healthyCount == 0 && degradedCount == 0) {
                riskLevel = "unavailable";
                unavailableModels++;
            } else if (healthyCount == 0) {
                riskLevel = "degraded";
                degradedModels++;
            } else if (healthyCount == 1 && !hasFallbackRedundancy) {
                riskLevel = "single_point";
                singlePointModels++;
            } else {
                riskLevel = "healthy";
                healthyModels++;
            }

            rows.add(new ResilienceMatrixView.ModelRow(
                    modelName,
                    m.getAliases().stream().sorted().toList(),
                    fallbacks,
                    policy,
                    m.isPriced(),
                    riskLevel,
                    healthyCount,
                    degradedCount,
                    totalServing,
                    cells));
        }

        // 已挂载渠道的模型优先展示（全熔断 > 仅偏慢 > 单点风险 > 高可用），目录中尚未挂渠道的模型排在末尾
        rows.sort(Comparator.comparingInt((ResilienceMatrixView.ModelRow r) -> r.totalChannelCount() > 0 ? 0 : 1)
                .thenComparingInt(r -> riskOrder(r.riskLevel()))
                .thenComparing(ResilienceMatrixView.ModelRow::model));

        ResilienceMatrixView.Summary summary = new ResilienceMatrixView.Summary(
                modelEntities.size(),
                healthyModels,
                singlePointModels,
                degradedModels,
                unavailableModels,
                channelEntities.size(),
                enabledChannels,
                openBreakerChannels,
                slowDegradedChannels);
        return new ResilienceMatrixView(summary, columns, rows);
    }

    private static String classifyCellStatus(boolean enabled, ChannelHealthStatus st) {
        if (!enabled) return "disabled";
        if ("OPEN".equals(st.state())) return "open";
        if ("HALF_OPEN".equals(st.state())) return "half_open";
        if (st.degraded()) return "degraded";
        return "healthy";
    }

    private static int riskOrder(String riskLevel) {
        return switch (riskLevel) {
            case "unavailable" -> 0;
            case "degraded" -> 1;
            case "single_point" -> 2;
            default -> 3;
        };
    }

    private static boolean hasCustomFallbackRedundancy(FallbackPolicy policy, String primaryModel) {
        if (policy == null || !policy.active()) return false;
        return policy.resolvedSteps().size() > 1
                || policy.resolvedSteps().stream().anyMatch(s -> !primaryModel.equals(s.model()));
    }
}
