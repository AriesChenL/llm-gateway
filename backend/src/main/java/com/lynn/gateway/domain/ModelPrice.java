package com.lynn.gateway.domain;

import java.math.BigDecimal;

/** 一个对外模型的价格（单位：美元 / 百万 token），可选附带长度阶梯与分时峰谷规则。 */
public record ModelPrice(String name, BigDecimal inputPrice, BigDecimal outputPrice,
                         BigDecimal cacheReadPrice, BigDecimal cacheWritePrice,
                         PricingRules pricingRules) {

    public ModelPrice(String name, BigDecimal inputPrice, BigDecimal outputPrice,
                      BigDecimal cacheReadPrice, BigDecimal cacheWritePrice) {
        this(name, inputPrice, outputPrice, cacheReadPrice, cacheWritePrice, null);
    }
}
