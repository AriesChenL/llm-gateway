package com.lynn.gateway.admin.dto;

import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.domain.PricingRules;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.util.List;

/**
 * 新建或整体更新一个对外模型。
 *
 * <p>标准统一定价时，四个价格（美元 / 百万 token）要么都填、要么都不填（未定价，调用会被拒绝）；
 * 开启上下文长度阶梯时，第 1 档单价会自动同步落入四个基础单价列。
 *
 * @param pricingRules   可选进阶定价规则（上下文长度阶梯、分时峰谷）
 * @param aliases        客户端别名，调用方用别名请求时按这个模型处理
 * @param fallbackModels 可选跨模型降级链（按顺序尝试的对外模型名，未启用自定义降级路径时生效）
 * @param fallbackPolicy 可选自定义降级路径策略（支持混合节点与空响应/拒答/错误过滤条件）
 */
public record ModelRequest(
        @NotBlank String name,
        @PositiveOrZero BigDecimal inputPrice,
        @PositiveOrZero BigDecimal outputPrice,
        @PositiveOrZero BigDecimal cacheReadPrice,
        @PositiveOrZero BigDecimal cacheWritePrice,
        PricingRules pricingRules,
        List<String> aliases,
        List<String> fallbackModels,
        FallbackPolicy fallbackPolicy) {

    public ModelRequest(String name, BigDecimal inputPrice, BigDecimal outputPrice,
                        BigDecimal cacheReadPrice, BigDecimal cacheWritePrice,
                        PricingRules pricingRules, List<String> aliases) {
        this(name, inputPrice, outputPrice, cacheReadPrice, cacheWritePrice, pricingRules, aliases, null, null);
    }

    public ModelRequest(String name, BigDecimal inputPrice, BigDecimal outputPrice,
                        BigDecimal cacheReadPrice, BigDecimal cacheWritePrice,
                        PricingRules pricingRules, List<String> aliases, List<String> fallbackModels) {
        this(name, inputPrice, outputPrice, cacheReadPrice, cacheWritePrice, pricingRules, aliases, fallbackModels, null);
    }
}
