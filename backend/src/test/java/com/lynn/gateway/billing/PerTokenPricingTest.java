package com.lynn.gateway.billing;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.Usage;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class PerTokenPricingTest {
    private final PerTokenPricing pricing = new PerTokenPricing();
    private final ModelPrice price = new ModelPrice("m", new BigDecimal("3"), new BigDecimal("15"),
            new BigDecimal("0.3"), new BigDecimal("3.75"));

    @Test
    void eachTokenTypeAtItsOwnPriceTimesRatio() {
        Usage u = new Usage();
        u.input = 5;
        u.output = 42;
        u.cacheRead = 900;
        u.cacheWrite = 100;
        // 期望费用：(5*3 + 42*15 + 900*0.3 + 100*3.75) / 1M * 1.5
        assertThat(pricing.cost(price, new BigDecimal("1.5"), u)).isEqualByComparingTo("0.001935");
    }

    @Test
    void singleCheapTokenStillCostsSomething() {
        Usage u = new Usage();
        u.cacheRead = 1;
        assertThat(pricing.cost(price, BigDecimal.ONE, u)).isEqualByComparingTo("0.0000003");
    }
}
