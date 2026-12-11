package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;

/** {@code groupRatio} 是扣费倍率；为 null 时新建按 1 处理，更新时保持不变。 */
public record UserRequest(@NotBlank String name, @PositiveOrZero BigDecimal groupRatio) {}
