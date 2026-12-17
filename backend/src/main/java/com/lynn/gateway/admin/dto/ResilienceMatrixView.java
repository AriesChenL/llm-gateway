package com.lynn.gateway.admin.dto;

import com.lynn.gateway.domain.FallbackPolicy;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 模型 × 渠道容灾覆盖矩阵视图：一眼识别单点风险模型、慢响应降权渠道与熔断缺口。 */
public record ResilienceMatrixView(
        Summary summary,
        List<ChannelColumn> channels,
        List<ModelRow> rows
) {
    public record Summary(
            int totalModels,
            int healthyModels,
            int singlePointModels,
            int degradedModels,
            int unavailableModels,
            int totalChannels,
            int enabledChannels,
            int openBreakerChannels,
            int slowDegradedChannels
    ) {}

    public record ChannelColumn(
            long id,
            String name,
            String protocol,
            int priority,
            int weight,
            boolean enabled,
            String state,
            boolean degraded,
            Integer p90TtftMs,
            Instant openUntil,
            Instant degradedUntil,
            String reason,
            int modelCount
    ) {}

    public record ModelRow(
            String model,
            List<String> aliases,
            List<String> fallbackModels,
            FallbackPolicy fallbackPolicy,
            boolean priced,
            String riskLevel,
            int healthyChannelCount,
            int degradedChannelCount,
            int totalChannelCount,
            Map<Long, Cell> cells
    ) {}

    public record Cell(
            String upstreamModel,
            String status,
            Integer p90TtftMs,
            String reason
    ) {}
}
