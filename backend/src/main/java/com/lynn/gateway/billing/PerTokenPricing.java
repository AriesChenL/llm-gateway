package com.lynn.gateway.billing;

import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.Usage;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * 向后兼容的 {@link PricingPolicy} 入口，内部完全委托给统一计费引擎 {@link PricingCalculator}。
 * Spring 容器中统一由 {@link PricingCalculator} 作为唯一主 Bean 注入，确保全站算费 100% 一致。
 */
public class PerTokenPricing implements PricingPolicy {
    private final PricingCalculator delegate = new PricingCalculator();

    @Override
    public BigDecimal cost(ModelPrice price, BigDecimal groupRatio, Usage usage) {
        return delegate.cost(price, groupRatio, usage);
    }

    @Override
    public BigDecimal cost(ModelPrice price, BigDecimal groupRatio, Usage usage, Instant timestamp) {
        return delegate.cost(price, groupRatio, usage, timestamp);
    }
}
