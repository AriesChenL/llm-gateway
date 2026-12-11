package com.lynn.gateway.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

public record UserSummary(long id, String name, BigDecimal balance, BigDecimal groupRatio, OffsetDateTime createdAt) {}
