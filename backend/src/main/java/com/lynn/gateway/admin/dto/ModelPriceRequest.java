package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;

/** 单位：美元 / 百万 token。 */
public record ModelPriceRequest(
        @NotBlank String name,
        @NotNull @PositiveOrZero BigDecimal inputPrice,
        @NotNull @PositiveOrZero BigDecimal outputPrice,
        @NotNull @PositiveOrZero BigDecimal cacheReadPrice,
        @NotNull @PositiveOrZero BigDecimal cacheWritePrice) {}
