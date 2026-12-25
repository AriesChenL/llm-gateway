package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.OfficialModelPrice;
import com.lynn.gateway.billing.PricingRulesValidator;
import com.lynn.gateway.domain.PricingRules;
import com.lynn.gateway.domain.PricingRules.LengthTier;
import com.lynn.gateway.domain.PricingRules.TimeWindow;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * 将 OpenRouter {@code GET /api/v1/models} 返回的 JSON 解析为网关统一的 {@link OfficialModelPrice} 列表。
 *
 * <ul>
 *   <li>自动跳过 {@code :batch} / {@code :tee} 变体以及动态路由（负价格）模型；</li>
 *   <li>将 per-token 美元单价精确换算为美元 / 百万 Token（保留最多 6 位小数，匹配 {@code numeric(20, 6)}）；</li>
 *   <li>自动将 OpenRouter {@code pricing.overrides} 中的 {@code min_prompt_tokens} 映射为长度阶梯，
 *       将 {@code utc_days}/{@code utc_start}/{@code utc_end} 映射为 UTC 分时覆盖规则，并用 {@link PricingRulesValidator} 校验。</li>
 * </ul>
 */
public final class OpenRouterPricingParser {
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000L);
    private static final int PRICE_SCALE = 6;

    /** 主流厂商排序优先级（越小越靠前）。 */
    private static final Map<String, Integer> PROVIDER_ORDER = Map.ofEntries(
            Map.entry("openai", 1),
            Map.entry("anthropic", 2),
            Map.entry("google", 3),
            Map.entry("deepseek", 4),
            Map.entry("glm", 5),
            Map.entry("qwen", 6),
            Map.entry("x-ai", 7),
            Map.entry("moonshotai", 8),
            Map.entry("minimax", 9),
            Map.entry("mistralai", 10),
            Map.entry("meta-llama", 11)
    );

    private static final Map<String, String> PROVIDER_LABELS = Map.ofEntries(
            Map.entry("openai", "OpenAI"),
            Map.entry("anthropic", "Anthropic"),
            Map.entry("google", "Google"),
            Map.entry("deepseek", "DeepSeek"),
            Map.entry("glm", "智谱 GLM"),
            Map.entry("qwen", "Qwen"),
            Map.entry("x-ai", "xAI"),
            Map.entry("moonshotai", "Kimi"),
            Map.entry("typesafe", "TypeSafe"),
            Map.entry("minimax", "MiniMax"),
            Map.entry("mistralai", "Mistral"),
            Map.entry("meta-llama", "Meta"),
            Map.entry("amazon", "Amazon"),
            Map.entry("nvidia", "NVIDIA"),
            Map.entry("cohere", "Cohere")
    );

    private static final Map<String, Integer> ISO_DAY = Map.of(
            "monday", 1, "tuesday", 2, "wednesday", 3, "thursday", 4,
            "friday", 5, "saturday", 6, "sunday", 7
    );

    private OpenRouterPricingParser() {}

    public static List<OfficialModelPrice> parse(JsonNode root) {
        JsonNode data = root == null ? null : root.path("data");
        if (data == null || !data.isArray()) return List.of();

        record RawItem(String provider, String providerLabel, String slug, String openrouterId,
                       String displayName, Integer contextLength, long created, boolean chat,
                       BigDecimal inputPrice, BigDecimal outputPrice, BigDecimal cacheReadPrice, BigDecimal cacheWritePrice,
                       PricingRules pricingRules) {}

        List<RawItem> parsed = new ArrayList<>();
        for (JsonNode node : data) {
            String id = text(node, "id");
            if (id == null || id.isBlank() || !id.contains("/")) continue;
            // 跳过异步批处理与可信执行环境变体
            if (id.endsWith(":batch") || id.endsWith(":tee")) continue;

            JsonNode pricing = node.path("pricing");
            if (!pricing.isObject()) continue;
            BigDecimal inputPrice = perMillionOrNull(pricing.get("prompt"));
            BigDecimal outputPrice = perMillionOrNull(pricing.get("completion"));
            // 负价格表示 OpenRouter 动态路由（如 openrouter/auto），跳过
            if (inputPrice == null || outputPrice == null
                    || inputPrice.signum() < 0 || outputPrice.signum() < 0) {
                continue;
            }
            // 没标缓存价不等于免费，按普通输入价计
            BigDecimal cacheRead = overridePrice(pricing.get("input_cache_read"), inputPrice);
            BigDecimal cacheWrite = overridePrice(pricing.get("input_cache_write"), inputPrice);

            int slash = id.indexOf('/');
            // 「~厂商/型号-latest」是始终指向最新版的别名
            String rawProvider = id.substring(id.startsWith("~") ? 1 : 0, slash).toLowerCase(Locale.ROOT);
            String slug = id.substring(slash + 1);
            if (slug.isBlank()) continue;

            String provider = normalizeProvider(rawProvider);
            String providerLabel = providerLabel(provider, rawProvider);
            String displayName = text(node, "name");
            Integer contextLength = node.path("context_length").isIntegralNumber()
                    ? node.path("context_length").asInt()
                    : null;
            long created = node.path("created").isIntegralNumber() ? node.path("created").asLong() : 0L;

            // 只输出文本的才是对话模型；音乐、图片与决策模型不参与热门推荐
            JsonNode modalities = node.path("architecture").path("output_modalities");
            boolean chat = modalities.isMissingNode()
                    || modalities.size() == 1 && "text".equals(modalities.path(0).asString(""));

            PricingRules rules = parseOverrides(pricing.get("overrides"), inputPrice, outputPrice, cacheRead, cacheWrite);
            parsed.add(new RawItem(provider, providerLabel, slug, id, displayName, contextLength, created, chat,
                    inputPrice, outputPrice, cacheRead, cacheWrite, rules));
        }

        // 主流厂商靠前，同厂商按 OpenRouter 创建时间倒序（最新模型在前）
        parsed.sort(Comparator
                .comparingInt((RawItem r) -> PROVIDER_ORDER.getOrDefault(r.provider(), 100))
                .thenComparing(RawItem::provider)
                .thenComparing(Comparator.comparingLong(RawItem::created).reversed())
                .thenComparing(RawItem::slug));

        // 若极少数跨厂商出现同名 slug，先到先用短名，后者保留 openrouterId 避免冲突
        Set<String> usedNames = new HashSet<>();
        Map<String, Integer> popularCountByProvider = new LinkedHashMap<>();
        List<OfficialModelPrice> result = new ArrayList<>(parsed.size());
        for (RawItem r : parsed) {
            String name = usedNames.add(r.slug().toLowerCase(Locale.ROOT)) ? r.slug() : r.openrouterId();
            usedNames.add(name.toLowerCase(Locale.ROOT));

            // 主力厂商各自前 3 个非 :free、非别名的对话模型标为热门，便于一键勾选
            boolean isCoreProvider = PROVIDER_ORDER.getOrDefault(r.provider(), 100) <= 8;
            int popSoFar = popularCountByProvider.getOrDefault(r.provider(), 0);
            boolean popular = isCoreProvider && r.chat() && !r.slug().endsWith(":free")
                    && !r.openrouterId().startsWith("~") && popSoFar < 3;
            if (popular) popularCountByProvider.put(r.provider(), popSoFar + 1);

            String note = buildNote(r.displayName(), r.openrouterId(), r.contextLength(), r.pricingRules());
            result.add(new OfficialModelPrice(
                    r.provider(), r.providerLabel(), name, r.openrouterId(), r.contextLength(),
                    List.of(),
                    r.inputPrice(), r.outputPrice(), r.cacheReadPrice(), r.cacheWritePrice(),
                    r.pricingRules(), popular, note));
        }
        return List.copyOf(result);
    }

    private static PricingRules parseOverrides(JsonNode overridesNode,
                                               BigDecimal baseIn, BigDecimal baseOut,
                                               BigDecimal baseCr, BigDecimal baseCw) {
        if (overridesNode == null || !overridesNode.isArray() || overridesNode.isEmpty()) return null;

        List<JsonNode> tierNodes = new ArrayList<>();
        List<JsonNode> timeNodes = new ArrayList<>();
        for (JsonNode ov : overridesNode) {
            if (!ov.isObject()) continue;
            if (ov.has("min_prompt_tokens") && ov.path("min_prompt_tokens").isIntegralNumber()) {
                tierNodes.add(ov);
            } else if (ov.has("utc_days") || ov.has("utc_start") || ov.has("utc_end")) {
                timeNodes.add(ov);
            }
        }

        List<LengthTier> tiers = buildLengthTiers(tierNodes, baseIn, baseOut, baseCr, baseCw);
        List<TimeWindow> windows = buildTimeWindows(timeNodes, baseIn, baseOut, baseCr, baseCw);
        if (tiers == null && windows == null) return null;

        try {
            return PricingRulesValidator.validateAndNormalize(new PricingRules(
                    tiers != null ? PricingRules.TIER_MODE_WHOLE : null,
                    tiers,
                    windows != null ? "UTC" : null,
                    windows));
        } catch (RuntimeException ignored) {
            // 外部规则格式异常时退回基础 4 价，不影响整批同步
            return null;
        }
    }

    private static List<LengthTier> buildLengthTiers(List<JsonNode> tierNodes,
                                                     BigDecimal baseIn, BigDecimal baseOut,
                                                     BigDecimal baseCr, BigDecimal baseCw) {
        if (tierNodes.isEmpty()) return null;
        // 按 min_prompt_tokens 升序去重，最多取前 4 个分界点（总档位 <= 5）
        Map<Long, JsonNode> byThreshold = new LinkedHashMap<>();
        tierNodes.stream()
                .filter(n -> n.path("min_prompt_tokens").asLong() > 0)
                .sorted(Comparator.comparingLong(n -> n.path("min_prompt_tokens").asLong()))
                .forEach(n -> byThreshold.putIfAbsent(n.path("min_prompt_tokens").asLong(), n));
        if (byThreshold.isEmpty()) return null;

        List<Map.Entry<Long, JsonNode>> entries = byThreshold.entrySet().stream()
                .limit(PricingRules.MAX_LENGTH_TIERS - 1L)
                .toList();

        List<LengthTier> tiers = new ArrayList<>(entries.size() + 1);
        BigDecimal curIn = baseIn;
        BigDecimal curOut = baseOut;
        BigDecimal curCr = baseCr;
        BigDecimal curCw = baseCw;

        for (Map.Entry<Long, JsonNode> entry : entries) {
            tiers.add(new LengthTier(entry.getKey(), curIn, curOut, curCr, curCw));
            JsonNode ov = entry.getValue();
            curIn = overridePrice(ov.get("prompt"), curIn);
            curOut = overridePrice(ov.get("completion"), curOut);
            curCr = overridePrice(ov.get("input_cache_read"), curCr);
            curCw = overridePrice(ov.get("input_cache_write"), curCw);
        }
        tiers.add(new LengthTier(null, curIn, curOut, curCr, curCw));
        return tiers;
    }

    private static List<TimeWindow> buildTimeWindows(List<JsonNode> timeNodes,
                                                     BigDecimal baseIn, BigDecimal baseOut,
                                                     BigDecimal baseCr, BigDecimal baseCw) {
        if (timeNodes.isEmpty()) return null;
        List<TimeWindow> windows = new ArrayList<>();
        int idx = 1;
        for (JsonNode ov : timeNodes) {
            if (windows.size() >= PricingRules.MAX_TIME_WINDOWS) break;
            BigDecimal ovIn = perMillionOrNull(ov.get("prompt"));
            BigDecimal ovOut = perMillionOrNull(ov.get("completion"));
            BigDecimal ovCr = perMillionOrNull(ov.get("input_cache_read"));
            BigDecimal ovCw = perMillionOrNull(ov.get("input_cache_write"));

            // 忽略价格与基础单价完全一致的冗余时段（例如 OpenRouter 会把标准时段也列进 overrides）
            if (samePrice(ovIn, baseIn) && samePrice(ovOut, baseOut)
                    && samePrice(ovCr, baseCr) && samePrice(ovCw, baseCw)) {
                continue;
            }
            if ((ovIn != null && ovIn.signum() < 0) || (ovOut != null && ovOut.signum() < 0)
                    || (ovCr != null && ovCr.signum() < 0) || (ovCw != null && ovCw.signum() < 0)) {
                continue;
            }

            List<Integer> days = parseUtcDays(ov.get("utc_days"));
            int startVal = ov.path("utc_start").isIntegralNumber() ? ov.path("utc_start").asInt() : 0;
            boolean hasEnd = ov.has("utc_end") && ov.path("utc_end").isIntegralNumber();
            int endVal = hasEnd ? ov.path("utc_end").asInt() : 2400;
            if (hasEnd && endVal == 0 && startVal > 0) endVal = 2400;

            String startTime = formatHhmm(startVal, false);
            String endTime = formatHhmm(endVal, true);
            if (startTime == null || endTime == null || startTime.equals(endTime)) continue;

            windows.add(new TimeWindow(
                    "UTC 分时 " + idx++,
                    startTime,
                    endTime,
                    days,
                    PricingRules.WINDOW_MODE_OVERRIDE,
                    null,
                    ovIn, ovOut, ovCr, ovCw));
        }
        return windows.isEmpty() ? null : windows;
    }

    private static List<Integer> parseUtcDays(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) return List.of(1, 2, 3, 4, 5, 6, 7);
        List<Integer> days = new ArrayList<>();
        for (JsonNode d : node) {
            if (!d.isString()) continue;
            Integer iso = ISO_DAY.get(d.asString().trim().toLowerCase(Locale.ROOT));
            if (iso != null) days.add(iso);
        }
        return days.isEmpty() ? List.of(1, 2, 3, 4, 5, 6, 7) : days;
    }

    private static String formatHhmm(int hhmm, boolean allow24) {
        if (allow24 && hhmm == 2400) return "24:00";
        if (hhmm < 0 || hhmm > 2359) return null;
        int h = hhmm / 100;
        int m = hhmm % 100;
        if (m > 59) return null;
        return String.format("%02d:%02d", h, m);
    }

    private static BigDecimal perMillionOrNull(JsonNode node) {
        if (node == null || node.isNull()) return null;
        String raw = node.isString() ? node.asString().trim() : node.asString();
        if (raw.isEmpty()) return null;
        try {
            BigDecimal perToken = new BigDecimal(raw);
            if (perToken.signum() < 0) return perToken;
            BigDecimal perMillion = perToken.multiply(MILLION).setScale(PRICE_SCALE, RoundingMode.HALF_UP).stripTrailingZeros();
            if (perMillion.signum() == 0) return BigDecimal.ZERO;
            return perMillion.scale() < 0 ? perMillion.setScale(0, RoundingMode.UNNECESSARY) : perMillion;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static BigDecimal overridePrice(JsonNode node, BigDecimal fallback) {
        BigDecimal parsed = perMillionOrNull(node);
        return parsed == null || parsed.signum() < 0 ? fallback : parsed;
    }

    private static boolean samePrice(BigDecimal candidate, BigDecimal base) {
        return candidate == null || candidate.compareTo(base) == 0;
    }

    private static String normalizeProvider(String raw) {
        return "z-ai".equals(raw) ? "glm" : raw;
    }

    private static String providerLabel(String provider, String raw) {
        String known = PROVIDER_LABELS.get(provider);
        if (known != null) return known;
        if (raw.isEmpty()) return "Other";
        return Character.toUpperCase(raw.charAt(0)) + raw.substring(1);
    }

    private static String buildNote(String displayName, String openrouterId, Integer contextLength, PricingRules rules) {
        List<String> parts = new ArrayList<>();
        if (displayName != null && !displayName.isBlank()) parts.add(displayName);
        else parts.add(openrouterId);
        if (contextLength != null && contextLength > 0) {
            parts.add("上下文 " + formatContext(contextLength));
        }
        if (rules != null && rules.hasLengthTiers()) parts.add("含长上下文阶梯价");
        if (rules != null && rules.hasTimeWindows()) parts.add("含 UTC 分时价");
        return String.join(" · ", parts);
    }

    private static String formatContext(int tokens) {
        if (tokens >= 1_000_000 && tokens % 1_000_000 == 0) return (tokens / 1_000_000) + "M";
        if (tokens >= 1000) return (tokens / 1000) + "K";
        return Integer.toString(tokens);
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.isString() ? v.asString() : null;
    }
}
