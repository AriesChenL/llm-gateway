package com.lynn.gateway.admin.dto;

import java.util.List;

/** 批量套用官方价格的执行汇总。 */
public record ApplyOfficialPricingResult(
        int created,
        int updated,
        int skipped,
        List<String> appliedModels,
        List<String> skippedModels
) {}
