package com.lynn.gateway.billing;

import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.Usage;
import java.math.BigDecimal;
import java.time.Instant;

/** 把一次请求的用量换算成费用（美元）。默认统一实现为 {@link PricingCalculator}。 */
public interface PricingPolicy {
    BigDecimal cost(ModelPrice price, BigDecimal channelMultiplier, Usage usage);

    default BigDecimal cost(ModelPrice price, BigDecimal channelMultiplier, Usage usage, Instant timestamp) {
        return cost(price, channelMultiplier, usage);
    }
}
