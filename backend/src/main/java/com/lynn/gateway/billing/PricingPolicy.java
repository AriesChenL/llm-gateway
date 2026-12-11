package com.lynn.gateway.billing;

import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.Usage;
import java.math.BigDecimal;

/** 把一次请求的用量换算成费用（美元）。换一个实现 bean 就能改变计价方式。 */
public interface PricingPolicy {
    BigDecimal cost(ModelPrice price, BigDecimal groupRatio, Usage usage);
}
