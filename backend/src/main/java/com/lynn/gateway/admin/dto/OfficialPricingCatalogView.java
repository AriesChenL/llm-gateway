package com.lynn.gateway.admin.dto;

import java.util.List;

/**
 * 官方价格库响应。
 *
 * @param source    数据源标识：{@code "openrouter"}（实时同步）或 {@code "builtin"}（离线内置兜底）
 * @param updatedAt 最近同步时间或内置版本
 * @param notice    非空时表示降级提示（如 OpenRouter 暂时不可达）
 */
public record OfficialPricingCatalogView(
        String source,
        String updatedAt,
        String notice,
        List<OfficialModelPrice> models
) {}
