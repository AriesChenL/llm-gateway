package com.lynn.gateway.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lynn.gateway.admin.ModelAdminService;
import com.lynn.gateway.admin.dto.ModelRequest;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.CatalogModel;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.PricingRules;
import com.lynn.gateway.domain.PricingRules.LengthTier;
import com.lynn.gateway.domain.PricingRules.TimeWindow;
import com.lynn.gateway.entity.ModelEntity;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

/**
 * 统一计费引擎 {@link PricingCalculator}、规则校验器 {@link PricingRulesValidator}
 * 与 {@link ModelAdminService} 定价同步的全面单元测试。
 */
class PricingCalculatorTest {

    private final PricingCalculator calculator = new PricingCalculator();

    private static BigDecimal bd(String s) {
        return new BigDecimal(s);
    }

    private static PricingRules gemini200kRules(String mode) {
        return new PricingRules(
                mode,
                List.of(
                        new LengthTier(200_000L, bd("1.25"), bd("10"), bd("0.31"), bd("1.25")),
                        new LengthTier(null, bd("2.5"), bd("15"), bd("0.625"), bd("2.5"))),
                null,
                null);
    }

    @Test
    void uniformPricingAndFreeAndNullModels() {
        ModelPrice standard = new ModelPrice("claude-sonnet", bd("3"), bd("15"), bd("0.3"), bd("3.75"));
        BigDecimal cost = calculator.calculate(standard, 5, 900, 100, 42, Instant.parse("2026-06-01T12:00:00Z"), bd("1.5"));
        // (5*3 + 900*0.3 + 100*3.75 + 42*15) / 1M * 1.5 = 1290 / 1M * 1.5 = 0.001935
        assertThat(cost).isEqualByComparingTo("0.001935");
        // 单 token 极小费用保留精度，不舍入为 0
        assertThat(calculator.calculate(standard, 0, 1, 0, 0, Instant.parse("2026-06-01T12:00:00Z"), BigDecimal.ONE))
                .isEqualByComparingTo("0.0000003");

        ModelPrice free = new ModelPrice("free-model", BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        assertThat(calculator.calculate(free, 500_000, 100_000, 0, 50_000, Instant.now(), bd("2")))
                .isEqualByComparingTo("0");

        assertThat(calculator.calculate(null, 100_000, 0, 0, 10_000, Instant.now(), BigDecimal.ONE))
                .isEqualByComparingTo("0");
    }

    @Test
    void wholeLengthTier_200kBoundary_includesCacheTokensInPromptLength() {
        ModelPrice model = new ModelPrice("gemini-2.5-pro", bd("1.25"), bd("10"), bd("0.31"), bd("1.25"),
                gemini200kRules("whole"));
        Instant ts = Instant.parse("2026-06-01T10:00:00Z");

        // 总 prompt = 120K input + 60K cacheRead + 20K cacheWrite = 200,000（恰好落入第 1 档）
        PricingCalculator.Breakdown atBoundary = calculator.calculateDetailed(
                model, 120_000, 60_000, 20_000, 10_000, ts, BigDecimal.ONE);
        assertThat(atBoundary.totalPromptTokens()).isEqualTo(200_000L);
        assertThat(atBoundary.matchedTierIndex()).isEqualTo(0);
        // (120000*1.25 + 60000*0.31 + 20000*1.25 + 10000*10) / 1M = (150000 + 18600 + 25000 + 100000)/1M = 0.2936
        assertThat(atBoundary.totalCostUsd()).isEqualByComparingTo("0.2936");

        // 总 prompt = 120,001 input + 60,000 cacheRead + 20,000 cacheWrite = 200,001（越界进入第 2 档，全量按第 2 档算）
        PricingCalculator.Breakdown overBoundary = calculator.calculateDetailed(
                model, 120_001, 60_000, 20_000, 10_000, ts, BigDecimal.ONE);
        assertThat(overBoundary.totalPromptTokens()).isEqualTo(200_001L);
        assertThat(overBoundary.matchedTierIndex()).isEqualTo(1);
        // (120001*2.5 + 60000*0.625 + 20000*2.5 + 10000*15) / 1M = (300002.5 + 37500 + 50000 + 150000)/1M = 0.5375025
        assertThat(overBoundary.totalCostUsd()).isEqualByComparingTo("0.5375025");
    }

    @Test
    void progressiveLengthTier_splitsPrefixAcrossTiersAndPricesOutputAtHighestTier() {
        ModelPrice twoTier = new ModelPrice("gemini-prog", bd("1.25"), bd("10"), bd("0.31"), bd("1.25"),
                gemini200kRules("progressive"));
        Instant ts = Instant.parse("2026-06-01T10:00:00Z");

        // 未越过 200K 时与 whole 模式完全一致
        BigDecimal progAt200k = calculator.calculate(twoTier, 120_000, 60_000, 20_000, 10_000, ts, BigDecimal.ONE);
        assertThat(progAt200k).isEqualByComparingTo("0.2936");

        // 纯未缓存输入 250K + 输出 10K：200K 按第 1 档(1.25) + 50K 按第 2 档(2.5) + 输出 10K 按第 2 档(15)
        PricingCalculator.Breakdown pureInput = calculator.calculateDetailed(
                twoTier, 250_000, 0, 0, 10_000, ts, BigDecimal.ONE);
        assertThat(pureInput.matchedTierIndex()).isEqualTo(1);
        assertThat(pureInput.progressiveSlices()).hasSize(2);
        assertThat(pureInput.progressiveSlices().get(0).inputTokens()).isEqualTo(200_000L);
        assertThat(pureInput.progressiveSlices().get(1).inputTokens()).isEqualTo(50_000L);
        // (200K*1.25 + 50K*2.5 + 10K*15) / 1M = (250K + 125K + 150K) / 1M = 0.525
        assertThat(pureInput.totalCostUsd()).isEqualByComparingTo("0.525");

        // 3 档混合 cacheRead -> cacheWrite -> input 精确切分校验
        PricingRules threeTiers = new PricingRules(
                "progressive",
                List.of(
                        new LengthTier(128_000L, bd("1"), bd("4"), bd("0.1"), bd("1.2")),
                        new LengthTier(256_000L, bd("2"), bd("8"), bd("0.2"), bd("2.4")),
                        new LengthTier(null, bd("4"), bd("16"), bd("0.4"), bd("4.8"))),
                null,
                null);
        ModelPrice triModel = new ModelPrice("tri", bd("1"), bd("4"), bd("0.1"), bd("1.2"), threeTiers);
        // cacheRead=100K, cacheWrite=50K, input=150K -> total=300K, output=10K
        // Tier0(cap 128K): 100K cr + 28K cw
        // Tier1(cap 128K): 22K cw + 106K in
        // Tier2(unlim):    44K in
        // Output(10K):     Tier2 (16)
        PricingCalculator.Breakdown tri = calculator.calculateDetailed(
                triModel, 150_000, 100_000, 50_000, 10_000, ts, BigDecimal.ONE);
        assertThat(tri.matchedTierIndex()).isEqualTo(2);
        assertThat(tri.progressiveSlices()).hasSize(3);
        assertThat(tri.progressiveSlices().getFirst().cacheReadTokens()).isEqualTo(100_000L);
        assertThat(tri.progressiveSlices().getFirst().cacheWriteTokens()).isEqualTo(28_000L);
        assertThat(tri.progressiveSlices().getFirst().inputTokens()).isEqualTo(0L);
        assertThat(tri.progressiveSlices().get(1).cacheWriteTokens()).isEqualTo(22_000L);
        assertThat(tri.progressiveSlices().get(1).inputTokens()).isEqualTo(106_000L);
        assertThat(tri.progressiveSlices().get(2).inputTokens()).isEqualTo(44_000L);
        // cr: 100K*0.1 = 10K -> 0.01
        // cw: 28K*1.2 + 22K*2.4 = 33.6K + 52.8K = 86.4K -> 0.0864
        // in: 106K*2 + 44K*4 = 212K + 176K = 388K -> 0.388
        // out: 10K*16 = 160K -> 0.16
        // total = 0.6444
        assertThat(tri.totalCostUsd()).isEqualByComparingTo("0.6444");

        // 0 prompt tokens + 非 0 output：按第 1 档输出价
        BigDecimal zeroPrompt = calculator.calculate(twoTier, 0, 0, 0, 10_000, ts, BigDecimal.ONE);
        assertThat(zeroPrompt).isEqualByComparingTo("0.1");
    }

    @Test
    void timeWindow_crossMidnightUtcAndDayOfWeekOwnership() {
        // DeepSeek UTC 16:30 -> 次日 00:30 每天 0.5x
        PricingRules deepSeekRules = new PricingRules(
                null, null, "UTC",
                List.of(new TimeWindow("谷时优惠", "16:30", "00:30", List.of(1, 2, 3, 4, 5, 6, 7),
                        "multiplier", bd("0.5"), null, null, null, null)));
        ModelPrice ds = new ModelPrice("deepseek-chat", bd("2"), bd("8"), bd("0.4"), bd("2"), deepSeekRules);

        // 1M input 常规价 $2，谷时 $1
        assertThat(calculator.calculate(ds, 1_000_000, 0, 0, 0, Instant.parse("2026-06-01T16:29:59Z"), BigDecimal.ONE))
                .isEqualByComparingTo("2");
        assertThat(calculator.calculate(ds, 1_000_000, 0, 0, 0, Instant.parse("2026-06-01T16:30:00Z"), BigDecimal.ONE))
                .isEqualByComparingTo("1");
        assertThat(calculator.calculate(ds, 1_000_000, 0, 0, 0, Instant.parse("2026-06-01T23:59:59Z"), BigDecimal.ONE))
                .isEqualByComparingTo("1");
        assertThat(calculator.calculate(ds, 1_000_000, 0, 0, 0, Instant.parse("2026-06-02T00:29:59Z"), BigDecimal.ONE))
                .isEqualByComparingTo("1");
        assertThat(calculator.calculate(ds, 1_000_000, 0, 0, 0, Instant.parse("2026-06-02T00:30:00Z"), BigDecimal.ONE))
                .isEqualByComparingTo("2");

        // 跨午夜星期归属：仅限周日 (7) 的 23:00 -> 次日 01:00
        // 2026-06-07 是周日，2026-06-08 是周一
        PricingRules sundayNight = new PricingRules(
                null, null, "UTC",
                List.of(new TimeWindow("周日深夜", "23:00", "01:00", List.of(7),
                        "multiplier", bd("0.5"), null, null, null, null)));
        ModelPrice sundayModel = new ModelPrice("sunday", bd("2"), bd("8"), bd("0.4"), bd("2"), sundayNight);

        // 周日 23:30 -> 当天周日(7) -> 命中
        assertThat(calculator.calculate(sundayModel, 1_000_000, 0, 0, 0, Instant.parse("2026-06-07T23:30:00Z"), BigDecimal.ONE))
                .isEqualByComparingTo("1");
        // 周一 00:15 -> 午夜后检查前一天=周日(7) -> 命中！
        assertThat(calculator.calculate(sundayModel, 1_000_000, 0, 0, 0, Instant.parse("2026-06-08T00:15:00Z"), BigDecimal.ONE))
                .isEqualByComparingTo("1");
        // 周日 00:15 -> 午夜后检查前一天=周六(6) -> 不命中！
        assertThat(calculator.calculate(sundayModel, 1_000_000, 0, 0, 0, Instant.parse("2026-06-07T00:15:00Z"), BigDecimal.ONE))
                .isEqualByComparingTo("2");
        // 周一 23:30 -> 当天周一(1) -> 不命中！
        assertThat(calculator.calculate(sundayModel, 1_000_000, 0, 0, 0, Instant.parse("2026-06-08T23:30:00Z"), BigDecimal.ONE))
                .isEqualByComparingTo("2");

        // 周一 -> 周日边界回绕测试：仅限周一(1) 的 23:00 -> 01:00
        PricingRules mondayNight = new PricingRules(
                null, null, "UTC",
                List.of(new TimeWindow("周一深夜", "23:00", "01:00", List.of(1),
                        "multiplier", bd("0.5"), null, null, null, null)));
        ModelPrice mondayModel = new ModelPrice("monday", bd("2"), bd("8"), bd("0.4"), bd("2"), mondayNight);
        // 周一 00:15 -> 前一天周日(7) 不在 [1] -> 不命中
        assertThat(calculator.calculate(mondayModel, 1_000_000, 0, 0, 0, Instant.parse("2026-06-08T00:15:00Z"), BigDecimal.ONE))
                .isEqualByComparingTo("2");
        // 周二 00:15 -> 前一天周一(1) 在 [1] -> 命中
        assertThat(calculator.calculate(mondayModel, 1_000_000, 0, 0, 0, Instant.parse("2026-06-09T00:15:00Z"), BigDecimal.ONE))
                .isEqualByComparingTo("1");
    }

    @Test
    void timeZoneConversion_overrideMode_andFullDay24hWindow() {
        // 2026-06-01T16:30:00Z = 2026-06-02 00:30:00 Asia/Shanghai（周二）
        Instant instant = Instant.parse("2026-06-01T16:30:00Z");

        PricingRules shanghaiNight = new PricingRules(
                null, null, "Asia/Shanghai",
                List.of(
                        // 仅覆盖 inputPrice 和 outputPrice，cacheRead/cacheWrite 沿用基础价
                        new TimeWindow("北京谷电", "00:00", "08:00", List.of(2),
                                "override", null, bd("0.5"), bd("2"), null, null),
                        // 第二条规则虽也匹配全天，但首条已命中，不会触发
                        new TimeWindow("兜底", "00:00", "24:00", List.of(),
                                "multiplier", bd("0.1"), null, null, null, null)));
        ModelPrice model = new ModelPrice("local-gpu", bd("2"), bd("10"), bd("0.4"), bd("2.5"), shanghaiNight);

        PricingCalculator.Breakdown bdRes = calculator.calculateDetailed(
                model, 1_000_000, 500_000, 200_000, 100_000, instant, BigDecimal.ONE);
        assertThat(bdRes.matchedWindowIndex()).isEqualTo(0);
        assertThat(bdRes.matchedWindowName()).isEqualTo("北京谷电");
        // input: 1M * 0.5 = 0.5; cr: 0.5M * 0.4 = 0.2; cw: 0.2M * 2.5 = 0.5; output: 0.1M * 2 = 0.2 -> total 1.4
        assertThat(bdRes.totalCostUsd()).isEqualByComparingTo("1.4");

        // 同一时刻在 UTC 下是周一 16:30，不匹配 "00:00->08:00 周二"，落入第二条 "00:00->24:00" 兜底 0.1x
        PricingRules utcSameRules = new PricingRules(null, null, "UTC", shanghaiNight.timeWindows());
        ModelPrice utcModel = new ModelPrice("local-gpu-utc", bd("2"), bd("10"), bd("0.4"), bd("2.5"), utcSameRules);
        PricingCalculator.Breakdown utcRes = calculator.calculateDetailed(
                utcModel, 1_000_000, 0, 0, 0, instant, BigDecimal.ONE);
        assertThat(utcRes.matchedWindowIndex()).isEqualTo(1);
        assertThat(utcRes.totalCostUsd()).isEqualByComparingTo("0.2");
    }

    @Test
    void combinedLengthTierAndTimeWindowWithChannelMultiplier() {
        // 阶梯 + 谷时倍率叠加 + 渠道倍率 1.2
        PricingRules combinedMult = new PricingRules(
                "whole",
                gemini200kRules("whole").lengthTiers(),
                "UTC",
                List.of(new TimeWindow("谷时半价", "16:30", "00:30", List.of(),
                        "multiplier", bd("0.5"), null, null, null, null)));
        ModelPrice modelMult = new ModelPrice("combo-m", bd("1.25"), bd("10"), bd("0.31"), bd("1.25"), combinedMult);
        // 250K input + 10K output 在 UTC 18:00：
        // 命中第 2 档 (in=2.5, out=15) -> 谷时 0.5x (in=1.25, out=7.5)
        // subtotal = (250K*1.25 + 10K*7.5)/1M = (312.5K + 75K)/1M = 0.3875
        // channelMultiplier 1.2 -> 0.465
        BigDecimal costMult = calculator.calculate(
                modelMult, 250_000, 0, 0, 10_000, Instant.parse("2026-06-01T18:00:00Z"), bd("1.2"));
        assertThat(costMult).isEqualByComparingTo("0.465");

        // 累进阶梯 + 覆盖单价（仅覆写 inputPrice=0.8，outputPrice 沿用第 2 档 15）
        PricingRules combinedOvr = new PricingRules(
                "progressive",
                gemini200kRules("progressive").lengthTiers(),
                "UTC",
                List.of(new TimeWindow("输入特价", "00:00", "06:00", List.of(),
                        "override", null, bd("0.8"), null, null, null)));
        ModelPrice modelOvr = new ModelPrice("combo-o", bd("1.25"), bd("10"), bd("0.31"), bd("1.25"), combinedOvr);
        // 250K input -> 0.25M * 0.8 = 0.20；10K output -> 0.01M * 15 = 0.15 -> total = 0.35
        BigDecimal costOvr = calculator.calculate(
                modelOvr, 250_000, 0, 0, 10_000, Instant.parse("2026-06-01T02:00:00Z"), BigDecimal.ONE);
        assertThat(costOvr).isEqualByComparingTo("0.35");
    }

    @Test
    void modelAdminServiceSyncsTier1ToFlatPricesAndSupportsRulesOnlyPricedCheck() {
        Map<String, ModelEntity> store = new ConcurrentHashMap<>();
        ModelRepository modelRepo = mock(ModelRepository.class);
        when(modelRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(store.get(inv.<String>getArgument(0))));
        when(modelRepo.save(any(ModelEntity.class))).thenAnswer(inv -> {
            ModelEntity e = inv.getArgument(0);
            store.put(e.getName(), e);
            return e;
        });
        when(modelRepo.findAllByOrderByNameAsc()).thenAnswer(_ -> store.values().stream()
                .sorted(Comparator.comparing(ModelEntity::getName)).toList());

        ChannelRepository channelRepo = mock(ChannelRepository.class);
        when(channelRepo.findAllByOrderByPriorityDescIdAsc()).thenReturn(List.of());
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        ModelAdminService admin = new ModelAdminService(modelRepo, channelRepo, events);

        // 仅传 pricingRules.lengthTiers（外层 4 价留 null）→ 自动将第 1 档同步落入基础 4 列
        admin.put(new ModelRequest("gemini-2.5-pro", null, null, null, null, gemini200kRules("whole"), List.of("g25p")));

        ModelEntity saved = store.get("gemini-2.5-pro");
        assertThat(saved.isPriced()).isTrue();
        assertThat(saved.toPrice().inputPrice()).isEqualByComparingTo("1.25");
        assertThat(saved.toPrice().outputPrice()).isEqualByComparingTo("10");
        assertThat(saved.toPrice().cacheReadPrice()).isEqualByComparingTo("0.31");
        assertThat(saved.toPrice().cacheWritePrice()).isEqualByComparingTo("1.25");
        assertThat(saved.toPrice().pricingRules().lengthTiers()).hasSize(2);

        List<CatalogModel> listed = admin.list();
        assertThat(listed).hasSize(1);
        assertThat(listed.getFirst().pricingRules()).isNotNull();
        assertThat(listed.getFirst().inputPrice()).isEqualByComparingTo("1.25");

        // 仅配置 timeWindows 但缺少基础 4 价 → 400
        PricingRules timeOnly = new PricingRules(null, null, "UTC",
                List.of(new TimeWindow("谷时", "16:30", "00:30", List.of(), "multiplier", bd("0.5"), null, null, null, null)));
        assertThatThrownBy(() -> admin.put(new ModelRequest("bad-time-only", null, null, null, null, timeOnly, List.of())))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).status()).isEqualTo(400));
    }

    @Test
    void validatorRejectsInvalidPricingRulesWith400() {
        // 1. 仅 1 档（少于 2 档）
        assertBadRequest(new PricingRules("whole",
                List.of(new LengthTier(null, bd("1"), bd("2"), bd("0.1"), bd("1"))), null, null));

        // 2. 超过 5 档
        assertBadRequest(new PricingRules("whole", List.of(
                new LengthTier(10_000L, bd("1"), bd("2"), bd("0.1"), bd("1")),
                new LengthTier(20_000L, bd("1"), bd("2"), bd("0.1"), bd("1")),
                new LengthTier(30_000L, bd("1"), bd("2"), bd("0.1"), bd("1")),
                new LengthTier(40_000L, bd("1"), bd("2"), bd("0.1"), bd("1")),
                new LengthTier(50_000L, bd("1"), bd("2"), bd("0.1"), bd("1")),
                new LengthTier(null, bd("2"), bd("4"), bd("0.2"), bd("2"))), null, null));

        // 3. 阈值非严格递增
        assertBadRequest(new PricingRules("whole", List.of(
                new LengthTier(200_000L, bd("1"), bd("2"), bd("0.1"), bd("1")),
                new LengthTier(200_000L, bd("2"), bd("4"), bd("0.2"), bd("2")),
                new LengthTier(null, bd("3"), bd("6"), bd("0.3"), bd("3"))), null, null));

        // 4. 末档 maxPromptTokens 不为 null
        assertBadRequest(new PricingRules("whole", List.of(
                new LengthTier(200_000L, bd("1"), bd("2"), bd("0.1"), bd("1")),
                new LengthTier(500_000L, bd("2"), bd("4"), bd("0.2"), bd("2"))), null, null));

        // 5. 负单价
        assertBadRequest(new PricingRules("whole", List.of(
                new LengthTier(200_000L, bd("-1"), bd("2"), bd("0.1"), bd("1")),
                new LengthTier(null, bd("2"), bd("4"), bd("0.2"), bd("2"))), null, null));

        // 6. 非法 lengthTierMode
        assertBadRequest(new PricingRules("stepped", gemini200kRules("whole").lengthTiers(), null, null));

        // 7. 非法 timeZone
        assertBadRequest(new PricingRules(null, null, "Mars/Olympus",
                List.of(new TimeWindow("谷时", "16:30", "00:30", List.of(), "multiplier", bd("0.5"), null, null, null, null))));

        // 8. 非法 HH:mm 格式
        assertBadRequest(new PricingRules(null, null, "UTC",
                List.of(new TimeWindow("谷时", "9:00", "12:00", List.of(), "multiplier", bd("0.5"), null, null, null, null))));

        // 9. startTime == endTime
        assertBadRequest(new PricingRules(null, null, "UTC",
                List.of(new TimeWindow("相等", "16:30", "16:30", List.of(), "multiplier", bd("0.5"), null, null, null, null))));

        // 10. daysOfWeek 越界
        assertBadRequest(new PricingRules(null, null, "UTC",
                List.of(new TimeWindow("非法星期", "00:00", "08:00", List.of(0, 8), "multiplier", bd("0.5"), null, null, null, null))));

        // 11. multiplier <= 0 或 > 10
        assertBadRequest(new PricingRules(null, null, "UTC",
                List.of(new TimeWindow("零倍率", "00:00", "08:00", List.of(), "multiplier", BigDecimal.ZERO, null, null, null, null))));
        assertBadRequest(new PricingRules(null, null, "UTC",
                List.of(new TimeWindow("超大倍率", "00:00", "08:00", List.of(), "multiplier", bd("10.1"), null, null, null, null))));

        // 12. override 负单价
        assertBadRequest(new PricingRules(null, null, "UTC",
                List.of(new TimeWindow("负覆盖", "00:00", "08:00", List.of(), "override", null, bd("-0.1"), null, null, null))));
    }

    @Test
    void pricingRulesJsonRoundTripHasNoExtraGetterFields() throws Exception {
        PricingRules original = new PricingRules(
                "whole",
                gemini200kRules("whole").lengthTiers(),
                "UTC",
                List.of(new TimeWindow("谷时优惠", "16:30", "00:30", List.of(1, 2, 3, 4, 5, 6, 7),
                        "multiplier", bd("0.5"), null, null, null, null)));

        // Jackson 3 (Spring Boot 4 / Hibernate 7)
        tools.jackson.databind.json.JsonMapper j3 = tools.jackson.databind.json.JsonMapper.builder().build();
        String json3 = j3.writeValueAsString(original);
        assertThat(json3).doesNotContain("\"empty\"");
        PricingRules back3 = j3.readValue(json3, PricingRules.class);
        assertThat(back3).isEqualTo(original);

        // Jackson 2 (classpath 兼容)
        com.fasterxml.jackson.databind.ObjectMapper j2 = new com.fasterxml.jackson.databind.ObjectMapper();
        String json2 = j2.writeValueAsString(original);
        assertThat(json2).doesNotContain("\"empty\"");
        PricingRules back2 = j2.readValue(json2, PricingRules.class);
        assertThat(back2).isEqualTo(original);
    }

    private static void assertBadRequest(PricingRules rules) {
        assertThatThrownBy(() -> PricingRulesValidator.validateAndNormalize(rules))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).status()).isEqualTo(400));
    }
}
