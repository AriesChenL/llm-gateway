package com.lynn.gateway.billing;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.PricingRules;
import com.lynn.gateway.domain.PricingRules.LengthTier;
import com.lynn.gateway.domain.PricingRules.TimeWindow;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link PricingRules} 严格校验与规范化器：所有非法配置均返回 HTTP 400（{@link GatewayException#badRequest}）并附带明确原因。
 */
public final class PricingRulesValidator {
    private static final Pattern HH_MM = Pattern.compile("^(\\d{2}):(\\d{2})$");
    private static final List<Integer> ALL_DAYS = List.of(1, 2, 3, 4, 5, 6, 7);
    private static final int MAX_WINDOW_NAME_LEN = 64;

    private PricingRulesValidator() {}

    /**
     * 校验并规范化定价规则；若长度阶梯与分时窗口均未启用则返回 {@code null}（标准统一定价）。
     */
    public static PricingRules validateAndNormalize(PricingRules raw) {
        if (raw == null) return null;

        boolean hasTiers = raw.lengthTiers() != null && !raw.lengthTiers().isEmpty();
        boolean hasWindows = raw.timeWindows() != null && !raw.timeWindows().isEmpty();

        if (!hasTiers && !hasWindows) {
            if (raw.lengthTierMode() != null && !raw.lengthTierMode().isBlank()) {
                normalizeTierMode(raw.lengthTierMode());
            }
            if (raw.timeZone() != null && !raw.timeZone().isBlank()) {
                validateZoneId(raw.timeZone());
            }
            return null;
        }

        String normalizedMode = null;
        List<LengthTier> normalizedTiers = null;
        if (hasTiers) {
            normalizedMode = normalizeTierMode(raw.lengthTierMode());
            normalizedTiers = validateTiers(raw.lengthTiers());
        } else if (raw.lengthTierMode() != null && !raw.lengthTierMode().isBlank()) {
            normalizeTierMode(raw.lengthTierMode());
        }

        String normalizedZone = null;
        List<TimeWindow> normalizedWindows = null;
        if (hasWindows) {
            normalizedZone = validateZoneId(raw.timeZone());
            normalizedWindows = validateTimeWindows(raw.timeWindows());
        } else if (raw.timeZone() != null && !raw.timeZone().isBlank()) {
            validateZoneId(raw.timeZone());
        }

        return new PricingRules(normalizedMode, normalizedTiers, normalizedZone, normalizedWindows);
    }

    private static String normalizeTierMode(String rawMode) {
        if (rawMode == null || rawMode.isBlank()) {
            return PricingRules.TIER_MODE_WHOLE;
        }
        String mode = rawMode.trim().toLowerCase(Locale.ROOT);
        if (!PricingRules.TIER_MODE_WHOLE.equals(mode) && !PricingRules.TIER_MODE_PROGRESSIVE.equals(mode)) {
            throw GatewayException.badRequest(
                    "lengthTierMode 必须是 whole 或 progressive，当前值: " + rawMode);
        }
        return mode;
    }

    private static List<LengthTier> validateTiers(List<LengthTier> tiers) {
        if (tiers.size() < PricingRules.MIN_LENGTH_TIERS || tiers.size() > PricingRules.MAX_LENGTH_TIERS) {
            throw GatewayException.badRequest(
                    "启用上下文长度阶梯时，档位数量必须在 " + PricingRules.MIN_LENGTH_TIERS
                            + " 到 " + PricingRules.MAX_LENGTH_TIERS + " 档之间");
        }
        List<LengthTier> result = new ArrayList<>(tiers.size());
        long prevMax = 0L;
        for (int i = 0; i < tiers.size(); i++) {
            LengthTier tier = tiers.get(i);
            int label = i + 1;
            if (tier == null) {
                throw GatewayException.badRequest("第 " + label + " 个长度档位不能为空");
            }
            boolean isLast = i == tiers.size() - 1;
            Long maxTokens = tier.maxPromptTokens();
            if (isLast) {
                if (maxTokens != null) {
                    throw GatewayException.badRequest(
                            "末档（第 " + label + " 档）的 maxPromptTokens 必须为 null（表示无上限）");
                }
            } else {
                if (maxTokens == null || maxTokens <= 0) {
                    throw GatewayException.badRequest(
                            "第 " + label + " 档的 maxPromptTokens 必须为大于 0 的整数");
                }
                if (i > 0 && maxTokens <= prevMax) {
                    throw GatewayException.badRequest(
                            "第 " + label + " 档的 maxPromptTokens (" + maxTokens
                                    + ") 必须严格大于上一档 (" + prevMax + ")");
                }
                prevMax = maxTokens;
            }
            requireNonNegativePrice(tier.inputPrice(), "第 " + label + " 档输入单价");
            requireNonNegativePrice(tier.outputPrice(), "第 " + label + " 档输出单价");
            requireNonNegativePrice(tier.cacheReadPrice(), "第 " + label + " 档缓存读单价");
            requireNonNegativePrice(tier.cacheWritePrice(), "第 " + label + " 档缓存写单价");
            result.add(new LengthTier(
                    maxTokens,
                    tier.inputPrice(),
                    tier.outputPrice(),
                    tier.cacheReadPrice(),
                    tier.cacheWritePrice()));
        }
        return List.copyOf(result);
    }

    private static String validateZoneId(String rawZone) {
        if (rawZone == null || rawZone.isBlank()) {
            throw GatewayException.badRequest("启用分时峰谷定价时必须指定合法的 IANA 时区（如 UTC、Asia/Shanghai）");
        }
        String tz = rawZone.trim();
        try {
            Objects.requireNonNull(ZoneId.of(tz));
        } catch (DateTimeException e) {
            throw GatewayException.badRequest("不支持的时区标识 timeZone: " + tz);
        }
        return tz;
    }

    private static List<TimeWindow> validateTimeWindows(List<TimeWindow> windows) {
        if (windows.size() > PricingRules.MAX_TIME_WINDOWS) {
            throw GatewayException.badRequest("分时峰谷时段最多支持 " + PricingRules.MAX_TIME_WINDOWS + " 条规则");
        }
        List<TimeWindow> result = new ArrayList<>(windows.size());
        for (int i = 0; i < windows.size(); i++) {
            TimeWindow w = windows.get(i);
            int label = i + 1;
            if (w == null) {
                throw GatewayException.badRequest("第 " + label + " 条分时规则不能为空");
            }
            String name = w.name() == null ? "" : w.name().trim();
            if (name.length() > MAX_WINDOW_NAME_LEN) {
                throw GatewayException.badRequest("第 " + label + " 条分时规则名称长度不能超过 " + MAX_WINDOW_NAME_LEN + " 字符");
            }
            String startStr = w.startTime() == null ? "" : w.startTime().trim();
            String endStr = w.endTime() == null ? "" : w.endTime().trim();
            int startMin = parseMinuteOfDay(startStr, false, "第 " + label + " 条分时规则的开始时间");
            int endMin = parseMinuteOfDay(endStr, true, "第 " + label + " 条分时规则的结束时间");
            if (startMin == endMin) {
                throw GatewayException.badRequest(
                        "第 " + label + " 条分时规则的开始时间与结束时间不能相同（如需全天请填 00:00 至 24:00）");
            }
            List<Integer> days = validateDaysOfWeek(w.daysOfWeek(), label);
            String mode = w.mode() == null ? "" : w.mode().trim().toLowerCase(Locale.ROOT);
            if (PricingRules.WINDOW_MODE_MULTIPLIER.equals(mode)) {
                BigDecimal mult = w.multiplier();
                if (mult == null || mult.compareTo(BigDecimal.ZERO) <= 0
                        || mult.compareTo(PricingRules.MAX_MULTIPLIER) > 0) {
                    throw GatewayException.badRequest(
                            "第 " + label + " 条分时规则为折扣倍率模式，multiplier 必须大于 0 且不超过 " + PricingRules.MAX_MULTIPLIER);
                }
                result.add(new TimeWindow(name, startStr, endStr, days, mode, mult, null, null, null, null));
            } else if (PricingRules.WINDOW_MODE_OVERRIDE.equals(mode)) {
                validateOptionalNonNegativePrice(w.inputPrice(), "第 " + label + " 条分时规则覆盖输入单价");
                validateOptionalNonNegativePrice(w.outputPrice(), "第 " + label + " 条分时规则覆盖输出单价");
                validateOptionalNonNegativePrice(w.cacheReadPrice(), "第 " + label + " 条分时规则覆盖缓存读单价");
                validateOptionalNonNegativePrice(w.cacheWritePrice(), "第 " + label + " 条分时规则覆盖缓存写单价");
                result.add(new TimeWindow(
                        name, startStr, endStr, days, mode, null,
                        w.inputPrice(), w.outputPrice(), w.cacheReadPrice(), w.cacheWritePrice()));
            } else {
                throw GatewayException.badRequest(
                        "第 " + label + " 条分时规则的 mode 必须是 multiplier 或 override，当前值: " + w.mode());
            }
        }
        return List.copyOf(result);
    }

    /**
     * 解析 {@code HH:mm} 为当日分钟数（0..1439；当 {@code allow24hEnd=true} 时允许 {@code 24:00} = 1440）。
     */
    public static int parseMinuteOfDay(String raw, boolean allow24hEnd, String fieldLabel) {
        if (raw == null || raw.isBlank()) {
            throw GatewayException.badRequest(fieldLabel + "不能为空，需为 HH:mm 格式");
        }
        Matcher m = HH_MM.matcher(raw);
        if (!m.matches()) {
            throw GatewayException.badRequest(fieldLabel + "格式非法（需为 HH:mm，如 16:30）: " + raw);
        }
        int hour = Integer.parseInt(m.group(1));
        int minute = Integer.parseInt(m.group(2));
        if (allow24hEnd && hour == 24 && minute == 0) {
            return 24 * 60;
        }
        if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            throw GatewayException.badRequest(fieldLabel + "超出有效时间范围: " + raw);
        }
        return hour * 60 + minute;
    }

    private static List<Integer> validateDaysOfWeek(List<Integer> rawDays, int ruleLabel) {
        if (rawDays == null || rawDays.isEmpty()) {
            return ALL_DAYS;
        }
        Set<Integer> normalized = new TreeSet<>();
        for (Integer day : rawDays) {
            if (day == null || day < 1 || day > 7) {
                throw GatewayException.badRequest(
                        "第 " + ruleLabel + " 条分时规则的 daysOfWeek 仅允许 1（周一）到 7（周日），当前含非法值: " + day);
            }
            normalized.add(day);
        }
        return List.copyOf(normalized);
    }

    private static void requireNonNegativePrice(BigDecimal value, String label) {
        if (value == null || value.compareTo(BigDecimal.ZERO) < 0) {
            throw GatewayException.badRequest(label + "必须填写且不能小于 0");
        }
    }

    private static void validateOptionalNonNegativePrice(BigDecimal value, String label) {
        if (value != null && value.compareTo(BigDecimal.ZERO) < 0) {
            throw GatewayException.badRequest(label + "不能小于 0");
        }
    }
}
