package com.lynn.gateway.admin.dto;

import java.util.List;

/**
 * 官方价格库响应。
 *
 * @param source    数据源标识：{@code "openrouter"}（实时同步）或 {@code "unavailable"}（拉取不可用）
 * @param updatedAt 最近同步时间（未成功同步时为 {@code null}）
 * @param notice    非空时表示异常或降级提示（如 OpenRouter 暂时不可达）
 */
public record OfficialPricingCatalogView(
        String source,
        String updatedAt,
        String notice,
        List<OfficialModelPrice> models
) {}
