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

    /** 基础 4 项单价全为 0 且不存在非零进阶定价规则时视为免费模型（不受余额/预算耗尽拦截）。 */
    public boolean isFree() {
        if (isNonZero(inputPrice) || isNonZero(outputPrice) || isNonZero(cacheReadPrice) || isNonZero(cacheWritePrice)) {
            return false;
        }
        if (pricingRules == null || pricingRules.hasNoRules()) return true;
        if (pricingRules.hasLengthTiers()) {
            for (PricingRules.LengthTier t : pricingRules.lengthTiers()) {
                if (isNonZero(t.inputPrice()) || isNonZero(t.outputPrice())
                        || isNonZero(t.cacheReadPrice()) || isNonZero(t.cacheWritePrice())) {
                    return false;
                }
            }
        }
        if (pricingRules.hasTimeWindows()) {
            for (PricingRules.TimeWindow w : pricingRules.timeWindows()) {
                if (PricingRules.WINDOW_MODE_OVERRIDE.equalsIgnoreCase(w.mode())) {
                    if (isNonZero(w.inputPrice()) || isNonZero(w.outputPrice())
                            || isNonZero(w.cacheReadPrice()) || isNonZero(w.cacheWritePrice())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean isNonZero(BigDecimal v) {
        return v != null && v.signum() != 0;
    }
}
