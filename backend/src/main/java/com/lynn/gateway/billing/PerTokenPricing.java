package com.lynn.gateway.billing;

import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.Usage;
import java.math.BigDecimal;
import java.math.RoundingMode;
import org.springframework.stereotype.Component;

/** 每种 token 按各自的百万 token 单价计费，再乘以用户倍率，保留 10 位小数。 */
@Component
public class PerTokenPricing implements PricingPolicy {
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

    @Override
    public BigDecimal cost(ModelPrice price, BigDecimal groupRatio, Usage usage) {
        BigDecimal perMillion = price.inputPrice().multiply(BigDecimal.valueOf(usage.input))
                .add(price.outputPrice().multiply(BigDecimal.valueOf(usage.output)))
                .add(price.cacheReadPrice().multiply(BigDecimal.valueOf(usage.cacheRead)))
                .add(price.cacheWritePrice().multiply(BigDecimal.valueOf(usage.cacheWrite)));
        return perMillion.multiply(groupRatio).divide(MILLION, 10, RoundingMode.HALF_UP);
    }
}
