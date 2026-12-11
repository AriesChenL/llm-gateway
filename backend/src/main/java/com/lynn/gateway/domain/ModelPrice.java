package com.lynn.gateway.domain;

import java.math.BigDecimal;

/** 一个对外模型的价格，单位为美元 / 百万 token。 */
public record ModelPrice(String name, BigDecimal inputPrice, BigDecimal outputPrice,
                         BigDecimal cacheReadPrice, BigDecimal cacheWritePrice) {}
