package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/** 新建或修改一条自定义熔断规则。状态码和关键词至少填一个。 */
public record BreakerRuleRequest(
        @NotBlank @Size(max = 100) String name,
        List<@NotNull @Min(400) @Max(599) Integer> statusCodes,
        @Size(max = 200) String keyword,
        @Min(1) @Max(BreakerSettingsBody.MAX_SECONDS) int openSeconds,
        Boolean enabled) {}
