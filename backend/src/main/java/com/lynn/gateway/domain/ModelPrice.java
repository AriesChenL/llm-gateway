package com.lynn.gateway.domain;

import java.math.BigDecimal;

/** 价格单位为美元 / 百万 token，按对外模型名区分。 */
public record ModelPrice(String name, BigDecimal inputPrice, BigDecimal outputPrice,
                         BigDecimal cacheReadPrice, BigDecimal cacheWritePrice) {}
