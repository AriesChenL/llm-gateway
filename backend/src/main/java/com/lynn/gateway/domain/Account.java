package com.lynn.gateway.domain;

import java.math.BigDecimal;

/** 计费需要的用户信息。 */
public record Account(long userId, BigDecimal balance, BigDecimal groupRatio) {}
