package com.lynn.gateway.admin.dto;

import com.lynn.gateway.domain.FallbackPolicy;
import jakarta.validation.constraints.NotBlank;

/** 单独更新或清空某个对外模型的自定义降级路径策略。 */
public record ModelFallbackPolicyRequest(
        @NotBlank String model,
        FallbackPolicy fallbackPolicy) {}
