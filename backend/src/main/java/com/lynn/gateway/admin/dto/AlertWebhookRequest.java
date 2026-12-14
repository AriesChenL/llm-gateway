package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import java.math.BigDecimal;
import java.util.List;

/**
 * 新建或修改告警 Webhook 配置。
 *
 * @param name                告警通道名称
 * @param provider            通道类型（generic / feishu / wecom / slack / discord）
 * @param url                 Webhook 地址（http/https）
 * @param secret              可选签名密钥；修改时留空表示保持原值不变，配合 {@code clearSecret=true} 可清空
 * @param clearSecret         修改时设为 true 清空原有签名密钥
 * @param events              订阅的事件类型代码列表
 * @param lowBalanceThreshold 用户低余额告警阈值（美元），默认 5.0
 * @param cooldownSeconds     同一目标同事件的冷却防刷屏时长（秒），默认 300
 * @param enabled             是否启用
 */
public record AlertWebhookRequest(
        @NotBlank String name,
        @NotBlank String provider,
        @NotBlank String url,
        String secret,
        Boolean clearSecret,
        @NotEmpty List<String> events,
        @DecimalMin("0") BigDecimal lowBalanceThreshold,
        @Min(0) @Max(86_400) Integer cooldownSeconds,
        Boolean enabled) {}
