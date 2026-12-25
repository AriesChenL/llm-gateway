package com.lynn.gateway.billing;

import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.PricingRules;
import com.lynn.gateway.domain.PricingRules.LengthTier;
import com.lynn.gateway.domain.PricingRules.TimeWindow;
import com.lynn.gateway.domain.Usage;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * 全站统一模型计费引擎：支持标准统一定价、上下文长度阶梯（全量按档 {@code whole} / 超额累进 {@code progressive}）、
 * 分时峰谷（折扣倍率 {@code multiplier} / 独立覆盖单价 {@code override}，含时区与跨午夜星期归属）以及组合叠加。
 *
 * <p>超额累进（{@code progressive}）口径与前端 {@code frontend/src/utils/pricing.ts} 严格逐行一致：
 * <ul>
 *   <li>总 Prompt Token = {@code inputTokens + cacheReadTokens + cacheWriteTokens}</li>
 *   <li>按 Prompt 上下文物理顺序（{@code cacheRead -> cacheWrite -> input}）依次落入各档位区间 {@code (prevMax, maxPromptTokens]}
 *       进行精确整数分档累进计价</li>
 *   <li>{@code outputTokens} 按 {@code totalPromptTokens} 命中的最高档单价计价</li>
 *   <li>若命中分时峰谷窗口，先对各生效档位应用该窗口（倍率缩放或非空字段覆盖），最后乘以渠道倍率并保留 10 位小数（HALF_UP）</li>
 * </ul>
 */
@Component
@Primary
public class PricingCalculator implements PricingPolicy {
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000L);
    private static final int COST_SCALE = 10;
    /** Anthropic 缓存写入：5 分钟档是输入价的 1.25 倍，1 小时档是 2 倍，即在配置的写入价上再加 60%。 */
    private static final BigDecimal LONG_CACHE_SURCHARGE = new BigDecimal("0.6");

    public record UnitPrices(
            BigDecimal inputPrice,
            BigDecimal outputPrice,
            BigDecimal cacheReadPrice,
            BigDecimal cacheWritePrice) {
        static final UnitPrices ZERO = new UnitPrices(
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
    }

    public record ProgressiveSlice(
            int tierIndex,
            long lowerExclusive,
            Long upperInclusive,
            long cacheReadTokens,
            long cacheWriteTokens,
            long inputTokens,
            UnitPrices effectivePrices,
            BigDecimal subtotalUsd) {}

    public record Breakdown(
            long totalPromptTokens,
            Integer matchedTierIndex,
            String lengthTierMode,
            Integer matchedWindowIndex,
            String matchedWindowName,
            UnitPrices effectivePrices,
            List<ProgressiveSlice> progressiveSlices,
            BigDecimal inputCostUsd,
            BigDecimal cacheReadCostUsd,
            BigDecimal cacheWriteCostUsd,
            BigDecimal outputCostUsd,
            BigDecimal subtotalUsd,
            BigDecimal channelMultiplier,
            BigDecimal totalCostUsd) {
        static final Breakdown ZERO = new Breakdown(
                0L, null, null, null, null, UnitPrices.ZERO, List.of(),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO);
    }

    @Override
    public BigDecimal cost(ModelPrice price, BigDecimal channelMultiplier, Usage usage) {
        return cost(price, channelMultiplier, usage, Instant.now());
    }

    @Override
    public BigDecimal cost(ModelPrice price, BigDecimal channelMultiplier, Usage usage, Instant timestamp) {
        if (price == null || usage == null) return BigDecimal.ZERO;
        Breakdown base = calculateDetailed(price, usage.input, usage.cacheRead, usage.cacheWrite, usage.output,
                timestamp, channelMultiplier);
        long longCache = Math.clamp(usage.cacheWrite1h, 0, Math.max(0, usage.cacheWrite));
        if (longCache == 0) return base.totalCostUsd();
        BigDecimal surcharge = base.effectivePrices().cacheWritePrice()
                .multiply(LONG_CACHE_SURCHARGE).multiply(BigDecimal.valueOf(longCache)).multiply(base.channelMultiplier())
                .divide(MILLION, COST_SCALE, RoundingMode.HALF_UP);
        return base.totalCostUsd().add(surcharge);
    }

    /**
     * 统一算费入口：计算单次请求的最终 USD 费用（保留 10 位小数，HALF_UP）。
     */
    public BigDecimal calculate(ModelPrice model,
                                long inputTokens,
                                long cacheReadTokens,
                                long cacheWriteTokens,
                                long outputTokens,
                                Instant timestamp,
                                BigDecimal channelMultiplier) {
        return calculateDetailed(model, inputTokens, cacheReadTokens, cacheWriteTokens, outputTokens,
                timestamp, channelMultiplier).totalCostUsd();
    }

    /**
     * 计算单次请求的费用及完整命中的档位/时段/分项拆算明细。
     */
    public Breakdown calculateDetailed(ModelPrice model,
                                       long inputTokens,
                                       long cacheReadTokens,
                                       long cacheWriteTokens,
                                       long outputTokens,
                                       Instant timestamp,
                                       BigDecimal channelMultiplier) {
        if (model == null) return Breakdown.ZERO;

        long input = Math.max(0L, inputTokens);
        long cacheRead = Math.max(0L, cacheReadTokens);
        long cacheWrite = Math.max(0L, cacheWriteTokens);
        long output = Math.max(0L, outputTokens);
        long totalPrompt = input + cacheRead + cacheWrite;
        Instant ts = timestamp != null ? timestamp : Instant.now();
        BigDecimal ratio = channelMultiplier != null ? channelMultiplier : BigDecimal.ONE;

        PricingRules rules = model.pricingRules();
        MatchedWindow matchedWindow = matchTimeWindow(rules, ts);
        TimeWindow window = matchedWindow == null ? null : matchedWindow.window();
        Integer matchedWindowIdx = matchedWindow == null ? null : matchedWindow.index();
        String matchedWindowName = matchedWindow == null ? null : matchedWindow.window().name();

        if (rules == null || !rules.hasLengthTiers()) {
            UnitPrices base = new UnitPrices(
                    safePrice(model.inputPrice()),
                    safePrice(model.outputPrice()),
                    safePrice(model.cacheReadPrice()),
                    safePrice(model.cacheWritePrice()));
            UnitPrices eff = applyTimeWindow(base, window);
            return buildFlatBreakdown(
                    totalPrompt, null, null, matchedWindowIdx, matchedWindowName,
                    eff, input, cacheRead, cacheWrite, output, ratio);
        }

        List<LengthTier> tiers = rules.lengthTiers();
        String tierMode = rules.resolvedLengthTierMode();
        int matchedTierIdx = findMatchedTierIndex(tiers, totalPrompt);
        LengthTier matchedTier = tiers.get(matchedTierIdx);
        UnitPrices effMatchedTier = applyTimeWindow(tierPrices(matchedTier), window);

        if (PricingRules.TIER_MODE_WHOLE.equals(tierMode)) {
            return buildFlatBreakdown(
                    totalPrompt, matchedTierIdx, tierMode, matchedWindowIdx, matchedWindowName,
                    effMatchedTier, input, cacheRead, cacheWrite, output, ratio);
        }

        // 超额累进（progressive）：按 cacheRead -> cacheWrite -> input 顺序精确切分落入各档区间，output 按最高命中档计价
        long prevMax = 0L;
        long remCacheRead = cacheRead;
        long remCacheWrite = cacheWrite;
        long remInput = input;

        BigDecimal inputPerMillion = BigDecimal.ZERO;
        BigDecimal cacheReadPerMillion = BigDecimal.ZERO;
        BigDecimal cacheWritePerMillion = BigDecimal.ZERO;
        List<ProgressiveSlice> slices = new ArrayList<>();

        for (int i = 0; i < tiers.size(); i++) {
            LengthTier tier = tiers.get(i);
            Long maxTokens = tier.maxPromptTokens();
            long lower = prevMax;
            long capacity = maxTokens == null ? Long.MAX_VALUE : Math.max(0L, maxTokens - lower);
            if (maxTokens != null) prevMax = maxTokens;

            long remCap = capacity;
            long sliceCr = Math.min(remCacheRead, remCap);
            remCacheRead -= sliceCr;
            remCap = subtractCapacity(remCap, sliceCr);

            long sliceCw = Math.min(remCacheWrite, remCap);
            remCacheWrite -= sliceCw;
            remCap = subtractCapacity(remCap, sliceCw);

            long sliceIn = Math.min(remInput, remCap);
            remInput -= sliceIn;

            long sliceTotal = sliceCr + sliceCw + sliceIn;
            if (sliceTotal > 0L) {
                UnitPrices effTier = applyTimeWindow(tierPrices(tier), window);
                BigDecimal sliceInPm = effTier.inputPrice().multiply(BigDecimal.valueOf(sliceIn));
                BigDecimal sliceCrPm = effTier.cacheReadPrice().multiply(BigDecimal.valueOf(sliceCr));
                BigDecimal sliceCwPm = effTier.cacheWritePrice().multiply(BigDecimal.valueOf(sliceCw));

                inputPerMillion = inputPerMillion.add(sliceInPm);
                cacheReadPerMillion = cacheReadPerMillion.add(sliceCrPm);
                cacheWritePerMillion = cacheWritePerMillion.add(sliceCwPm);

                BigDecimal sliceSubtotal = sliceInPm.add(sliceCrPm).add(sliceCwPm)
                        .divide(MILLION, COST_SCALE, RoundingMode.HALF_UP);
                slices.add(new ProgressiveSlice(
                        i, lower, maxTokens, sliceCr, sliceCw, sliceIn, effTier, sliceSubtotal));
            }
            if (remCacheRead == 0L && remCacheWrite == 0L && remInput == 0L) {
                break;
            }
        }

        BigDecimal outputPerMillion = effMatchedTier.outputPrice().multiply(BigDecimal.valueOf(output));
        BigDecimal totalPerMillion = inputPerMillion
                .add(cacheReadPerMillion)
                .add(cacheWritePerMillion)
                .add(outputPerMillion);

        BigDecimal subtotalUsd = totalPerMillion.divide(MILLION, COST_SCALE, RoundingMode.HALF_UP);
        BigDecimal totalUsd = totalPerMillion.multiply(ratio).divide(MILLION, COST_SCALE, RoundingMode.HALF_UP);

        return new Breakdown(
                totalPrompt,
                matchedTierIdx,
                tierMode,
                matchedWindowIdx,
                matchedWindowName,
                effMatchedTier,
                List.copyOf(slices),
                inputPerMillion.divide(MILLION, COST_SCALE, RoundingMode.HALF_UP),
                cacheReadPerMillion.divide(MILLION, COST_SCALE, RoundingMode.HALF_UP),
                cacheWritePerMillion.divide(MILLION, COST_SCALE, RoundingMode.HALF_UP),
                outputPerMillion.divide(MILLION, COST_SCALE, RoundingMode.HALF_UP),
                subtotalUsd,
                ratio,
                totalUsd);
    }

    private static Breakdown buildFlatBreakdown(long totalPrompt,
                                                Integer matchedTierIdx,
                                                String tierMode,
                                                Integer matchedWindowIdx,
                                                String matchedWindowName,
                                                UnitPrices eff,
                                                long input,
                                                long cacheRead,
                                                long cacheWrite,
                                                long output,
                                                BigDecimal ratio) {
        BigDecimal inputPerMillion = eff.inputPrice().multiply(BigDecimal.valueOf(input));
        BigDecimal cacheReadPerMillion = eff.cacheReadPrice().multiply(BigDecimal.valueOf(cacheRead));
        BigDecimal cacheWritePerMillion = eff.cacheWritePrice().multiply(BigDecimal.valueOf(cacheWrite));
        BigDecimal outputPerMillion = eff.outputPrice().multiply(BigDecimal.valueOf(output));
        BigDecimal totalPerMillion = inputPerMillion
                .add(cacheReadPerMillion)
                .add(cacheWritePerMillion)
                .add(outputPerMillion);

        BigDecimal subtotalUsd = totalPerMillion.divide(MILLION, COST_SCALE, RoundingMode.HALF_UP);
        BigDecimal totalUsd = totalPerMillion.multiply(ratio).divide(MILLION, COST_SCALE, RoundingMode.HALF_UP);

        return new Breakdown(
                totalPrompt,
                matchedTierIdx,
                tierMode,
                matchedWindowIdx,
                matchedWindowName,
                eff,
                List.of(),
                inputPerMillion.divide(MILLION, COST_SCALE, RoundingMode.HALF_UP),
                cacheReadPerMillion.divide(MILLION, COST_SCALE, RoundingMode.HALF_UP),
                cacheWritePerMillion.divide(MILLION, COST_SCALE, RoundingMode.HALF_UP),
                outputPerMillion.divide(MILLION, COST_SCALE, RoundingMode.HALF_UP),
                subtotalUsd,
                ratio,
                totalUsd);
    }

    private static int findMatchedTierIndex(List<LengthTier> tiers, long totalPromptTokens) {
        for (int i = 0; i < tiers.size(); i++) {
            Long max = tiers.get(i).maxPromptTokens();
            if (max == null || totalPromptTokens <= max) {
                return i;
            }
        }
        return tiers.size() - 1;
    }

    private record MatchedWindow(int index, TimeWindow window) {}

    private static MatchedWindow matchTimeWindow(PricingRules rules, Instant timestamp) {
        if (rules == null || !rules.hasTimeWindows()) return null;
        String tz = rules.timeZone() == null || rules.timeZone().isBlank() ? "UTC" : rules.timeZone().trim();
        ZoneId zoneId = ZoneId.of(tz);
        ZonedDateTime zdt = timestamp.atZone(zoneId);
        int localMin = zdt.getHour() * 60 + zdt.getMinute();
        int todayIso = zdt.getDayOfWeek().getValue();
        int yesterdayIso = zdt.getDayOfWeek().minus(1).getValue();

        List<TimeWindow> windows = rules.timeWindows();
        for (int i = 0; i < windows.size(); i++) {
            TimeWindow w = windows.get(i);
            if (windowMatches(w, localMin, todayIso, yesterdayIso)) {
                return new MatchedWindow(i, w);
            }
        }
        return null;
    }

    private static boolean windowMatches(TimeWindow w, int localMin, int todayIso, int yesterdayIso) {
        int startMin = PricingRulesValidator.parseMinuteOfDay(w.startTime(), false, "startTime");
        int endMin = PricingRulesValidator.parseMinuteOfDay(w.endTime(), true, "endTime");
        if (startMin < endMin) {
            return localMin >= startMin && localMin < endMin && dayMatches(w.daysOfWeek(), todayIso);
        }
        // 跨午夜时段 [startTime, 24:00) ∪ [00:00, endTime)
        if (localMin >= startMin) {
            return dayMatches(w.daysOfWeek(), todayIso);
        }
        if (localMin < endMin) {
            // 午夜后的前半段属于前一天的跨夜窗口，校验前一天的星期归属
            return dayMatches(w.daysOfWeek(), yesterdayIso);
        }
        return false;
    }

    private static boolean dayMatches(List<Integer> daysOfWeek, int isoDay) {
        return daysOfWeek == null || daysOfWeek.isEmpty() || daysOfWeek.contains(isoDay);
    }

    private static UnitPrices applyTimeWindow(UnitPrices base, TimeWindow window) {
        if (window == null) return base;
        if (PricingRules.WINDOW_MODE_MULTIPLIER.equalsIgnoreCase(window.mode())) {
            BigDecimal m = window.multiplier() != null ? window.multiplier() : BigDecimal.ONE;
            return new UnitPrices(
                    base.inputPrice().multiply(m),
                    base.outputPrice().multiply(m),
                    base.cacheReadPrice().multiply(m),
                    base.cacheWritePrice().multiply(m));
        }
        if (PricingRules.WINDOW_MODE_OVERRIDE.equalsIgnoreCase(window.mode())) {
            return new UnitPrices(
                    window.inputPrice() != null ? window.inputPrice() : base.inputPrice(),
                    window.outputPrice() != null ? window.outputPrice() : base.outputPrice(),
                    window.cacheReadPrice() != null ? window.cacheReadPrice() : base.cacheReadPrice(),
                    window.cacheWritePrice() != null ? window.cacheWritePrice() : base.cacheWritePrice());
        }
        return base;
    }

    private static UnitPrices tierPrices(LengthTier tier) {
        return new UnitPrices(
                safePrice(tier.inputPrice()),
                safePrice(tier.outputPrice()),
                safePrice(tier.cacheReadPrice()),
                safePrice(tier.cacheWritePrice()));
    }

    private static BigDecimal safePrice(BigDecimal price) {
        return price == null ? BigDecimal.ZERO : price;
    }

    private static long subtractCapacity(long capacity, long used) {
        return capacity == Long.MAX_VALUE ? Long.MAX_VALUE : capacity - used;
    }
}
