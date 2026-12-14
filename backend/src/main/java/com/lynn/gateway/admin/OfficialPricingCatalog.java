package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.OfficialModelPrice;
import com.lynn.gateway.admin.dto.OfficialPricingCatalogView;
import com.lynn.gateway.billing.PricingRulesValidator;
import com.lynn.gateway.domain.PricingRules;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 统一模型标价库：优先实时拉取 OpenRouter 公共模型标价（{@code GET /api/v1/models}，本地缓存 15 分钟，支持手动刷新）；
 * 当网络不可达或离线测试时自动降级到内置快照 {@code classpath:official-model-pricing.json}。
 */
@Component
public class OfficialPricingCatalog {
    private static final Logger log = LoggerFactory.getLogger(OfficialPricingCatalog.class);
    private static final Pattern DATE_SUFFIX = Pattern.compile("-(20\\d{2}-?\\d{2}-?\\d{2}|\\d{4})$");
    private static final Duration CACHE_TTL = Duration.ofMinutes(15);
    private static final DateTimeFormatter SYNC_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    @FunctionalInterface
    interface RemoteFetcher {
        List<OfficialModelPrice> fetch() throws IOException;
    }

    private record IndexedCatalog(
            OfficialPricingCatalogView view,
            Instant fetchedAt,
            boolean live,
            Map<String, OfficialModelPrice> exactIndex,
            Map<String, OfficialModelPrice> normalizedIndex
    ) {}

    private final IndexedCatalog builtin;
    private final OkHttpClient httpClient;
    private final RemoteFetcher remoteFetcher;
    private volatile IndexedCatalog active;

    /** 供离线单元测试使用：仅加载内置兜底价格库，不访问外部网络。 */
    public OfficialPricingCatalog(JsonMapper json) {
        this(json, null, null);
    }

    OfficialPricingCatalog(JsonMapper json, RemoteFetcher remoteFetcher) {
        this(json, null, remoteFetcher);
    }

    private OfficialPricingCatalog(JsonMapper json, OkHttpClient httpClient, RemoteFetcher remoteFetcher) {
        this.builtin = index(loadBuiltin(json), Instant.EPOCH, false);
        this.httpClient = httpClient;
        this.remoteFetcher = remoteFetcher;
        this.active = this.builtin;
    }

    @Autowired
    public OfficialPricingCatalog(
            JsonMapper json,
            @Value("${gateway.pricing.openrouter-url:https://openrouter.ai/api/v1/models}") String openrouterUrl) {
        this.builtin = index(loadBuiltin(json), Instant.EPOCH, false);
        if (openrouterUrl == null || openrouterUrl.isBlank()) {
            this.httpClient = null;
            this.remoteFetcher = null;
        } else {
            this.httpClient = new OkHttpClient.Builder()
                    .connectTimeout(Duration.ofSeconds(8))
                    .readTimeout(Duration.ofSeconds(15))
                    .build();
            this.remoteFetcher = buildHttpFetcher(json, this.httpClient, openrouterUrl);
        }
        this.active = this.builtin;
    }

    @PreDestroy
    void shutdown() {
        if (httpClient != null) {
            httpClient.dispatcher().executorService().close();
            httpClient.connectionPool().evictAll();
        }
    }

    public OfficialPricingCatalogView catalog() {
        return catalog(false);
    }

    /**
     * 获取标价库。
     *
     * @param forceRefresh 为 {@code true} 时忽略 15 分钟缓存，强制向 OpenRouter 拉取最新标价
     */
    public OfficialPricingCatalogView catalog(boolean forceRefresh) {
        return current(forceRefresh).view();
    }

    /** 按官方规范名或 OpenRouter ID 精确查找（供批量应用接口使用）。 */
    public Optional<OfficialModelPrice> findByOfficialName(String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        IndexedCatalog snap = current(false);
        return Optional.ofNullable(snap.exactIndex().get(name.trim().toLowerCase(Locale.ROOT)));
    }

    /**
     * 智能匹配官方标价：支持标准名、OpenRouter ID（如 {@code openai/gpt-5.4}）、别名、
     * 厂商前缀、日期快照后缀及点/短横线差异。
     */
    public Optional<OfficialModelPrice> match(String rawName) {
        if (rawName == null || rawName.isBlank()) return Optional.empty();
        IndexedCatalog snap = current(false);
        String trimmed = rawName.trim().toLowerCase(Locale.ROOT);
        OfficialModelPrice direct = snap.exactIndex().get(trimmed);
        if (direct != null) return Optional.of(direct);

        String stripped = stripVendorPrefix(trimmed);
        direct = snap.exactIndex().get(stripped);
        if (direct != null) return Optional.of(direct);

        String withoutDate = DATE_SUFFIX.matcher(stripped).replaceFirst("");
        direct = snap.exactIndex().get(withoutDate);
        if (direct != null) return Optional.of(direct);

        OfficialModelPrice norm = snap.normalizedIndex().get(normalizeKey(stripped));
        if (norm != null) return Optional.of(norm);

        return Optional.ofNullable(snap.normalizedIndex().get(normalizeKey(withoutDate)));
    }

    private IndexedCatalog current(boolean forceRefresh) {
        if (remoteFetcher == null) return builtin;
        IndexedCatalog snap = active;
        Instant now = Instant.now();
        if (!forceRefresh && snap.live() && Duration.between(snap.fetchedAt(), now).compareTo(CACHE_TTL) < 0) {
            return snap;
        }
        synchronized (this) {
            snap = active;
            now = Instant.now();
            if (!forceRefresh && snap.live() && Duration.between(snap.fetchedAt(), now).compareTo(CACHE_TTL) < 0) {
                return snap;
            }
            try {
                List<OfficialModelPrice> remoteModels = remoteFetcher.fetch();
                if (remoteModels != null && !remoteModels.isEmpty()) {
                    OfficialPricingCatalogView liveView = new OfficialPricingCatalogView(
                            "openrouter", SYNC_TIME_FMT.format(now), null, remoteModels);
                    IndexedCatalog refreshed = index(liveView, now, true);
                    active = refreshed;
                    log.info("synced {} models from OpenRouter pricing catalog", remoteModels.size());
                    return refreshed;
                }
            } catch (IOException | RuntimeException e) {
                log.warn("failed to fetch OpenRouter pricing catalog, falling back to cached/builtin: {}", e.getMessage());
                if (snap.live()) {
                    OfficialPricingCatalogView staleView = new OfficialPricingCatalogView(
                            snap.view().source(), snap.view().updatedAt(),
                            "OpenRouter 刷新失败（" + e.getMessage() + "），继续展示上次同步结果",
                            snap.view().models());
                    return index(staleView, snap.fetchedAt(), true);
                }
                OfficialPricingCatalogView fallbackView = new OfficialPricingCatalogView(
                        "builtin", builtin.view().updatedAt(),
                        "无法连接 OpenRouter，当前已回退内置参考价",
                        builtin.view().models());
                return index(fallbackView, Instant.EPOCH, false);
            }
            return snap;
        }
    }

    private static RemoteFetcher buildHttpFetcher(JsonMapper json, OkHttpClient client, String url) {
        return () -> {
            Request req = new Request.Builder()
                    .url(url.trim())
                    .header("Accept", "application/json")
                    .header("User-Agent", "llm-gateway")
                    .get()
                    .build();
            try (Response res = client.newCall(req).execute()) {
                if (!res.isSuccessful()) {
                    throw new IOException("HTTP " + res.code());
                }
                ResponseBody body = res.body();
                if (body == null) throw new IOException("empty response body");
                JsonNode root = json.readTree(body.byteStream());
                return OpenRouterPricingParser.parse(root);
            }
        };
    }

    private static IndexedCatalog index(OfficialPricingCatalogView view, Instant fetchedAt, boolean live) {
        Map<String, OfficialModelPrice> exact = new LinkedHashMap<>();
        Map<String, OfficialModelPrice> norm = new LinkedHashMap<>();
        for (OfficialModelPrice item : view.models()) {
            exact.putIfAbsent(item.name().toLowerCase(Locale.ROOT), item);
            norm.putIfAbsent(normalizeKey(item.name()), item);
            if (item.openrouterId() != null && !item.openrouterId().isBlank()) {
                exact.putIfAbsent(item.openrouterId().toLowerCase(Locale.ROOT), item);
                norm.putIfAbsent(normalizeKey(item.openrouterId()), item);
            }
            for (String alias : item.aliases()) {
                exact.putIfAbsent(alias.toLowerCase(Locale.ROOT), item);
                norm.putIfAbsent(normalizeKey(alias), item);
            }
        }
        return new IndexedCatalog(view, fetchedAt, live, exact, norm);
    }

    private static OfficialPricingCatalogView loadBuiltin(JsonMapper json) {
        ClassPathResource resource = new ClassPathResource("official-model-pricing.json");
        try (InputStream in = resource.getInputStream()) {
            OfficialPricingCatalogView raw = json.readValue(in, OfficialPricingCatalogView.class);
            List<OfficialModelPrice> normalized = raw.models().stream().map(m -> {
                PricingRules rules = PricingRulesValidator.validateAndNormalize(m.pricingRules());
                List<String> aliases = m.aliases() == null ? List.of() : List.copyOf(m.aliases());
                return new OfficialModelPrice(
                        m.provider(), m.providerLabel(), m.name(), m.openrouterId(), m.contextLength(), aliases,
                        m.inputPrice(), m.outputPrice(), m.cacheReadPrice(), m.cacheWritePrice(),
                        rules, m.popular(), m.note());
            }).toList();
            return new OfficialPricingCatalogView("builtin", raw.updatedAt(), null, normalized);
        } catch (IOException e) {
            throw new IllegalStateException("failed to load official-model-pricing.json", e);
        }
    }

    private static String stripVendorPrefix(String s) {
        int slash = s.lastIndexOf('/');
        return slash >= 0 && slash < s.length() - 1 ? s.substring(slash + 1) : s;
    }

    private static String normalizeKey(String s) {
        return s.toLowerCase(Locale.ROOT).replace('.', '-').replace('_', '-');
    }
}
