package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;

/** 充值金额（美元），负数用于冲正充错的金额。 */
public record TopUpRequest(@NotNull BigDecimal amount) {}
