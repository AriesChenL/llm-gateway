package com.lynn.gateway.admin.dto;

import com.lynn.gateway.domain.PricingRules;
import java.math.BigDecimal;
import java.util.List;

/**
 * 官方 / OpenRouter 模型价格条目（单位：美元 / 百万 Token）。
 *
 * @param openrouterId  OpenRouter 原始模型 ID（如 {@code openai/gpt-5.4}），内置兜底条目可为空
 * @param contextLength 上下文长度（Token 数），未知时为 null
 */
public record OfficialModelPrice(
        String provider,
        String providerLabel,
        String name,
        String openrouterId,
        Integer contextLength,
        List<String> aliases,
        BigDecimal inputPrice,
        BigDecimal outputPrice,
        BigDecimal cacheReadPrice,
        BigDecimal cacheWritePrice,
        PricingRules pricingRules,
        boolean popular,
        String note
) {}
