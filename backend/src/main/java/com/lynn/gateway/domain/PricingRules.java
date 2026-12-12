package com.lynn.gateway.domain;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;
import java.util.List;

/**
 * 模型的进阶定价规则（以 JSONB 存于 {@code models.pricing_rules}，为 {@code null} 时表示标准统一定价）。
 *
 * <p>支持两类可自由组合的能力：
 * <ul>
 *   <li>上下文长度阶梯（{@code lengthTiers}）：按总 Prompt Token（普通输入 + 缓存读 + 缓存写）分档，
 *       支持「全量按档 ({@code whole})」与「超额累进 ({@code progressive})」两种计费模式</li>
 *   <li>分时峰谷（{@code timeWindows}）：按指定 IANA 时区、时间段（支持跨午夜）与 ISO 星期匹配首个生效规则，
 *       支持「折扣倍率 ({@code multiplier})」与「独立覆盖单价 ({@code override})」</li>
 * </ul>
 * 同时启用时固定按「先长度阶梯、再叠加首个命中分时规则」顺序计算。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PricingRules(
        String lengthTierMode,
        List<LengthTier> lengthTiers,
        String timeZone,
        List<TimeWindow> timeWindows) {

    public static final String TIER_MODE_WHOLE = "whole";
    public static final String TIER_MODE_PROGRESSIVE = "progressive";
    public static final String WINDOW_MODE_MULTIPLIER = "multiplier";
    public static final String WINDOW_MODE_OVERRIDE = "override";

    public static final int MIN_LENGTH_TIERS = 2;
    public static final int MAX_LENGTH_TIERS = 5;
    public static final int MAX_TIME_WINDOWS = 24;
    public static final BigDecimal MAX_MULTIPLIER = BigDecimal.TEN;

    /**
     * 单个上下文长度档位：闭区间上限 {@code maxPromptTokens}（{@code <= maxPromptTokens}），
     * 末档必须为 {@code null} 表示无上限（{@code > 上一档上限}）。单价单位均为 USD / 1M tokens。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LengthTier(
            Long maxPromptTokens,
            BigDecimal inputPrice,
            BigDecimal outputPrice,
            BigDecimal cacheReadPrice,
            BigDecimal cacheWritePrice) {}

    /**
     * 单个分时峰谷窗口：按 {@code timeZone} 本地时间匹配；
     * 当 {@code endTime < startTime} 时视为跨午夜 {@code [startTime, 24:00) ∪ [00:00, endTime)}。
     * {@code daysOfWeek} 为 ISO-8601 星期（1=周一 .. 7=周日），空或全选表示每天。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TimeWindow(
            String name,
            String startTime,
            String endTime,
            List<Integer> daysOfWeek,
            String mode,
            BigDecimal multiplier,
            BigDecimal inputPrice,
            BigDecimal outputPrice,
            BigDecimal cacheReadPrice,
            BigDecimal cacheWritePrice) {}

    public boolean hasLengthTiers() {
        return lengthTiers != null && !lengthTiers.isEmpty();
    }

    public boolean hasTimeWindows() {
        return timeWindows != null && !timeWindows.isEmpty();
    }

    /** 注意不命名为 isEmpty()，避免被 Jackson 误识别为 JSON 字段 "empty"。 */
    public boolean hasNoRules() {
        return !hasLengthTiers() && !hasTimeWindows();
    }

    public String resolvedLengthTierMode() {
        return TIER_MODE_PROGRESSIVE.equalsIgnoreCase(lengthTierMode)
                ? TIER_MODE_PROGRESSIVE
                : TIER_MODE_WHOLE;
    }
}
