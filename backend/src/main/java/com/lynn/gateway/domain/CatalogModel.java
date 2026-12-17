package com.lynn.gateway.domain;

import java.math.BigDecimal;
import java.util.List;

/**
 * 模型目录里的一项，给管理员看：统一名、基础价格（未定价时全为 null）、可选高级定价规则、别名、跨模型降级链、
 * 可选自定义降级路径策略，以及由哪些渠道提供。
 */
public record CatalogModel(String name, BigDecimal inputPrice, BigDecimal outputPrice, BigDecimal cacheReadPrice,
                           BigDecimal cacheWritePrice, PricingRules pricingRules,
                           List<String> aliases, List<String> fallbackModels, FallbackPolicy fallbackPolicy,
                           List<Deployment> deployments) {

    public CatalogModel(String name, BigDecimal inputPrice, BigDecimal outputPrice, BigDecimal cacheReadPrice,
                        BigDecimal cacheWritePrice, PricingRules pricingRules,
                        List<String> aliases, List<String> fallbackModels, List<Deployment> deployments) {
        this(name, inputPrice, outputPrice, cacheReadPrice, cacheWritePrice, pricingRules,
                aliases, fallbackModels, null, deployments);
    }

    /** 某个渠道提供这个模型，在该渠道上游叫 {@code upstreamModel}。 */
    public record Deployment(long channelId, String channelName, String upstreamModel, boolean enabled) {}
}
