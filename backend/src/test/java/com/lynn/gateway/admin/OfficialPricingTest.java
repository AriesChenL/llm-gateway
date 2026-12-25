package com.lynn.gateway.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lynn.gateway.admin.dto.ApplyOfficialPricingRequest;
import com.lynn.gateway.admin.dto.ApplyOfficialPricingResult;
import com.lynn.gateway.admin.dto.OfficialModelPrice;
import com.lynn.gateway.admin.dto.OfficialPricingCatalogView;
import com.lynn.gateway.catalog.CatalogChangedEvent;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.PricingRules;
import com.lynn.gateway.entity.ModelEntity;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelRepository;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.json.JsonMapper;

class OfficialPricingTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final OfficialPricingCatalog catalog = new OfficialPricingCatalog(OfficialPricingTest::sampleModels);

    private static List<OfficialModelPrice> sampleModels() {
        PricingRules geminiTiers = new PricingRules("whole", List.of(
                new PricingRules.LengthTier(200_000L, new BigDecimal("1.25"), new BigDecimal("10"), new BigDecimal("0.31"), BigDecimal.ZERO),
                new PricingRules.LengthTier(null, new BigDecimal("2.5"), new BigDecimal("15"), new BigDecimal("0.625"), BigDecimal.ZERO)),
                null, null);
        return List.of(
                new OfficialModelPrice("openai", "OpenAI", "gpt-5", "openai/gpt-5", 400_000, List.of(),
                        new BigDecimal("1.25"), new BigDecimal("10"), new BigDecimal("0.125"), BigDecimal.ZERO,
                        null, true, "GPT-5"),
                new OfficialModelPrice("openai", "OpenAI", "gpt-4o", "openai/gpt-4o", 128_000, List.of(),
                        new BigDecimal("2.5"), new BigDecimal("10"), new BigDecimal("1.25"), BigDecimal.ZERO,
                        null, true, "GPT-4o"),
                new OfficialModelPrice("anthropic", "Anthropic", "claude-sonnet-4-5", "anthropic/claude-sonnet-4.5", 200_000,
                        List.of("claude-sonnet-4.5"),
                        new BigDecimal("3"), new BigDecimal("15"), new BigDecimal("0.3"), new BigDecimal("3.75"),
                        null, true, "Claude Sonnet 4.5"),
                new OfficialModelPrice("gemini", "Google Gemini", "gemini-2.5-pro", "google/gemini-2.5-pro", 1_000_000, List.of(),
                        new BigDecimal("1.25"), new BigDecimal("10"), new BigDecimal("0.31"), BigDecimal.ZERO,
                        geminiTiers, true, "Gemini 2.5 Pro")
        );
    }

    @Test
    void loadsAndValidatesOfficialCatalogAndSupportsSmartMatching() {
        assertThat(catalog.catalog().source()).isEqualTo("openrouter");
        assertThat(catalog.catalog().updatedAt()).isNotBlank();
        assertThat(catalog.catalog().models()).hasSize(4);

        // 精确、别名、厂商前缀、日期快照与点/短横线归一化均可命中
        assertThat(catalog.match("gpt-5")).get().extracting(m -> m.inputPrice().toPlainString()).isEqualTo("1.25");
        assertThat(catalog.match("openai/gpt-4o-2024-11-20")).get().extracting(OfficialModelPrice::name).isEqualTo("gpt-4o");
        assertThat(catalog.match("claude-sonnet-4.5")).get().extracting(OfficialModelPrice::name).isEqualTo("claude-sonnet-4-5");
        assertThat(catalog.match("anthropic/claude-sonnet-4-5-20250929")).get()
                .extracting(OfficialModelPrice::name).isEqualTo("claude-sonnet-4-5");
        assertThat(catalog.match("gemini-2.5-pro")).get().satisfies(m -> {
            assertThat(m.pricingRules()).isNotNull();
            assertThat(m.pricingRules().hasLengthTiers()).isTrue();
            assertThat(m.pricingRules().lengthTiers()).hasSize(2);
        });
        assertThat(catalog.match("non-existent-custom-model")).isEmpty();
    }

    @Test
    void batchApplyCreatesUpdatesSkipsAndProtectsExistingCustomPrices() {
        Map<String, ModelEntity> store = new ConcurrentHashMap<>();
        ModelEntity customGpt4o = new ModelEntity("gpt-4o");
        customGpt4o.price(new ModelPrice("gpt-4o", new BigDecimal("9.99"), new BigDecimal("19.99"),
                BigDecimal.ZERO, BigDecimal.ZERO));
        store.put("gpt-4o", customGpt4o);

        // 已存在但未定价的 gemini-2.5-pro
        store.put("gemini-2.5-pro", new ModelEntity("gemini-2.5-pro"));

        // 另一个模型已经占用了别名 claude-sonnet-4.5，用于验证批量应用不会因别名冲突失败
        ModelEntity blocker = new ModelEntity("custom-sonnet");
        blocker.replaceAliases(Set.of("claude-sonnet-4.5"));
        store.put("custom-sonnet", blocker);

        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        ModelAdminService service = newService(store, events);

        ApplyOfficialPricingResult r1 = service.applyOfficialPricing(
                new ApplyOfficialPricingRequest(List.of("gpt-4o", "gemini-2.5-pro", "claude-sonnet-4-5"), false, true, false));
        assertThat(r1.created()).isEqualTo(1);
        assertThat(r1.updated()).isEqualTo(1);
        assertThat(r1.skipped()).isEqualTo(1);
        assertThat(r1.skippedModels()).containsExactly("gpt-4o");
        assertThat(store.get("gpt-4o").toPrice().inputPrice()).isEqualByComparingTo("9.99");
        assertThat(store.get("gemini-2.5-pro").toPrice().pricingRules().hasLengthTiers()).isTrue();
        // 冲突别名自动跳过，不中断导入
        assertThat(store.get("claude-sonnet-4-5").getAliases()).doesNotContain("claude-sonnet-4.5");
        assertThat(store.get("claude-sonnet-4-5").toPrice().cacheWritePrice()).isEqualByComparingTo("3.75");

        // 开启 overwriteExisting 后可覆盖已有价格
        ApplyOfficialPricingResult r2 = service.applyOfficialPricing(
                new ApplyOfficialPricingRequest(List.of("gpt-4o"), true, false, false));
        assertThat(r2.updated()).isEqualTo(1);
        assertThat(store.get("gpt-4o").toPrice().inputPrice()).isEqualByComparingTo("2.5");
        verify(events, times(2)).publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.MODELS));
    }

    @Test
    void syncExistingCatalogFillsUnpricedMatchedModelsOnly() {
        Map<String, ModelEntity> store = new ConcurrentHashMap<>();
        store.put("claude-sonnet-4-5-20250929", new ModelEntity("claude-sonnet-4-5-20250929"));
        store.put("unknown-private-llm", new ModelEntity("unknown-private-llm"));
        ModelEntity alreadyPriced = new ModelEntity("gpt-5");
        alreadyPriced.price(new ModelPrice("gpt-5", new BigDecimal("8"), new BigDecimal("16"),
                BigDecimal.ZERO, BigDecimal.ZERO));
        store.put("gpt-5", alreadyPriced);

        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        ModelAdminService service = newService(store, events);

        ApplyOfficialPricingResult res = service.applyOfficialPricing(
                new ApplyOfficialPricingRequest(List.of(), false, false, true));
        assertThat(res.updated()).isEqualTo(1);
        assertThat(res.skipped()).isEqualTo(2);
        assertThat(res.appliedModels()).containsExactly("claude-sonnet-4-5-20250929");
        assertThat(store.get("claude-sonnet-4-5-20250929").toPrice().inputPrice()).isEqualByComparingTo("3");
        assertThat(store.get("gpt-5").toPrice().inputPrice()).isEqualByComparingTo("8");
        assertThat(store.get("unknown-private-llm").toPrice()).isNull();
    }

    @Test
    void parsesOpenRouterModelsWithLengthTiersTimeWindowsAndFiltering() {
        String payload = """
                {
                  "data": [
                    {
                      "id": "openrouter/auto",
                      "name": "Auto Router",
                      "pricing": {"prompt": "-1", "completion": "-1"}
                    },
                    {
                      "id": "openai/gpt-6.3-astra:batch",
                      "name": "GPT-6.3 Batch",
                      "pricing": {"prompt": "0.000004", "completion": "0.00002"}
                    },
                    {
                      "id": "openai/gpt-6.3-astra",
                      "name": "OpenAI: GPT-6.3 Astra",
                      "context_length": 400000,
                      "created": 1760000000,
                      "pricing": {
                        "prompt": "0.000008",
                        "completion": "0.00004",
                        "input_cache_read": "0.0000004",
                        "input_cache_write": "0.00001",
                        "overrides": [
                          {
                            "min_prompt_tokens": 272000,
                            "prompt": "0.000016",
                            "completion": "0.00006",
                            "input_cache_read": "0.0000008",
                            "input_cache_write": "0.00002"
                          }
                        ]
                      }
                    },
                    {
                      "id": "deepseek/deepseek-v4.1-flash-1017",
                      "name": "DeepSeek V4.1 Flash",
                      "context_length": 128000,
                      "created": 1759000000,
                      "pricing": {
                        "prompt": "0.0000003",
                        "completion": "0.0000012",
                        "input_cache_read": "0.000000006",
                        "overrides": [
                          {"utc_days": ["saturday", "sunday"], "prompt": "0.00000015", "completion": "0.0000006", "input_cache_read": "0.000000003"},
                          {"utc_days": ["monday", "tuesday"], "utc_start": 100, "utc_end": 400, "prompt": "0.0000003", "completion": "0.0000012", "input_cache_read": "0.000000006"},
                          {"utc_days": ["monday", "tuesday"], "utc_start": 1000, "utc_end": 0, "prompt": "0.00000015", "completion": "0.0000006", "input_cache_read": "0.000000003"}
                        ]
                      }
                    },
                    {
                      "id": "z-ai/glm-5.4",
                      "name": "Z.AI: GLM 5.4",
                      "context_length": 200000,
                      "created": 1758000000,
                      "pricing": {
                        "prompt": "0.0000014",
                        "completion": "0.0000044",
                        "input_cache_read": "0.00000026"
                      }
                    }
                  ]
                }""";

        List<OfficialModelPrice> parsed = OpenRouterPricingParser.parse(json.readTree(payload));
        assertThat(parsed).extracting(OfficialModelPrice::name)
                .containsExactly("gpt-6.3-astra", "deepseek-v4.1-flash-1017", "glm-5.4");

        OfficialModelPrice gpt = parsed.getFirst();
        assertThat(gpt.openrouterId()).isEqualTo("openai/gpt-6.3-astra");
        assertThat(gpt.inputPrice()).isEqualByComparingTo("8");
        assertThat(gpt.outputPrice()).isEqualByComparingTo("40");
        assertThat(gpt.cacheReadPrice()).isEqualByComparingTo("0.4");
        assertThat(gpt.cacheWritePrice()).isEqualByComparingTo("10");
        assertThat(gpt.pricingRules().lengthTiers()).hasSize(2);
        assertThat(gpt.pricingRules().lengthTiers().get(0).maxPromptTokens()).isEqualTo(272_000L);
        assertThat(gpt.pricingRules().lengthTiers().get(1).inputPrice()).isEqualByComparingTo("16");

        OfficialModelPrice ds = parsed.get(1);
        assertThat(ds.pricingRules().timeZone()).isEqualTo("UTC");
        // 与基础价一致的 01:00-04:00 被去重，保留周末全天与 10:00-24:00 两个谷时窗口
        assertThat(ds.pricingRules().timeWindows()).hasSize(2);
        assertThat(ds.pricingRules().timeWindows().get(1).startTime()).isEqualTo("10:00");
        assertThat(ds.pricingRules().timeWindows().get(1).endTime()).isEqualTo("24:00");

        OfficialModelPrice glm = parsed.get(2);
        assertThat(glm.provider()).isEqualTo("glm");
        assertThat(glm.providerLabel()).isEqualTo("智谱 GLM");
        assertThat(glm.inputPrice()).isEqualByComparingTo("1.4");
    }

    @Test
    void remoteSyncCachesResultsSupportsForceRefreshAndFallsBackWhenOffline() {
        AtomicInteger calls = new AtomicInteger();
        OfficialModelPrice remoteItem = new OfficialModelPrice(
                "openai", "OpenAI", "gpt-6.3-astra", "openai/gpt-6.3-astra", 400_000, List.of(),
                new BigDecimal("8"), new BigDecimal("40"), new BigDecimal("0.4"), new BigDecimal("10"),
                null, true, "OpenAI: GPT-6.3 Astra");

        OfficialPricingCatalog liveCatalog = new OfficialPricingCatalog(() -> {
            calls.incrementAndGet();
            return List.of(remoteItem);
        });

        OfficialPricingCatalogView first = liveCatalog.catalog(false);
        assertThat(first.source()).isEqualTo("openrouter");
        assertThat(first.notice()).isNull();
        assertThat(liveCatalog.match("openai/gpt-6.3-astra")).isPresent();
        assertThat(liveCatalog.match("gpt-6.3-astra")).isPresent();
        // 缓存命中，不重复请求
        liveCatalog.catalog(false);
        assertThat(calls.get()).isEqualTo(1);
        // 强制刷新
        liveCatalog.catalog(true);
        assertThat(calls.get()).isEqualTo(2);

        // 首次拉取即远程不可达时，返回 unavailable 与明确提示（不回退过时静态价）
        OfficialPricingCatalog offlineCatalog = new OfficialPricingCatalog(() -> {
            throw new IOException("connection refused");
        });
        OfficialPricingCatalogView failed = offlineCatalog.catalog(false);
        assertThat(failed.source()).isEqualTo("unavailable");
        assertThat(failed.notice()).contains("OpenRouter");
        assertThat(failed.models()).isEmpty();
    }

    private ModelAdminService newService(Map<String, ModelEntity> store, ApplicationEventPublisher events) {
        ModelRepository modelRepo = mock(ModelRepository.class);
        ChannelRepository channelRepo = mock(ChannelRepository.class);
        when(modelRepo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(store.get(inv.getArgument(0, String.class))));
        when(modelRepo.existsById(anyString())).thenAnswer(inv -> store.containsKey(inv.getArgument(0, String.class)));
        when(modelRepo.findAllByOrderByNameAsc()).thenAnswer(_ -> store.values().stream()
                .sorted(Comparator.comparing(ModelEntity::getName)).toList());
        when(modelRepo.findModelByAlias(anyString())).thenAnswer(inv -> {
            String alias = inv.getArgument(0);
            return store.values().stream()
                    .filter(e -> e.getAliases().contains(alias))
                    .map(ModelEntity::getName)
                    .findFirst();
        });
        when(modelRepo.save(any(ModelEntity.class))).thenAnswer(inv -> {
            ModelEntity e = inv.getArgument(0);
            store.put(e.getName(), e);
            return e;
        });
        return new ModelAdminService(modelRepo, channelRepo, events, catalog);
    }

    @Test
    void decisionModelsArePricedButNotRecommendedForChat() {
        List<OfficialModelPrice> parsed = OpenRouterPricingParser.parse(json.readTree("""
                {"data":[
                 {"id":"google/gemini-decision-2","created":3,"architecture":{"output_modalities":["decisions"]},"pricing":{"prompt":"0.0000001","completion":"0"}},
                 {"id":"~google/gemini-latest","created":2,"architecture":{"output_modalities":["text"]},"pricing":{"prompt":"0.000001","completion":"0.000002"}},
                 {"id":"google/gemini-4","created":1,"architecture":{"output_modalities":["text"]},"pricing":{"prompt":"0.000001","completion":"0.000002"}}]}"""));
        assertThat(parsed).extracting(OfficialModelPrice::provider).containsOnly("google");
        assertThat(parsed).filteredOn(OfficialModelPrice::popular).extracting(OfficialModelPrice::name).containsExactly("gemini-4");
        assertThat(parsed.getFirst().inputPrice()).isEqualByComparingTo("0.1");
    }
}
