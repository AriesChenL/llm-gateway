package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.BreakerSettingsBody;
import com.lynn.gateway.admin.dto.ConfigImportRequest;
import com.lynn.gateway.admin.dto.ConfigImportResult;
import com.lynn.gateway.admin.dto.ConfigSnapshot;
import com.lynn.gateway.alert.AlertDispatcher;
import com.lynn.gateway.alert.AlertEventType;
import com.lynn.gateway.alert.AlertProvider;
import com.lynn.gateway.alert.WebhookUrls;
import com.lynn.gateway.audit.AdminAuditService;
import com.lynn.gateway.billing.PricingRulesValidator;
import com.lynn.gateway.breaker.BreakerSettings;
import com.lynn.gateway.breaker.StoredBreakerSettings;
import com.lynn.gateway.catalog.CatalogChangedEvent;
import com.lynn.gateway.cluster.ClusterBroadcaster;
import com.lynn.gateway.cluster.ClusterEvent;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.ChannelSummary;
import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.PricingRules;
import com.lynn.gateway.domain.TraceHeaderSettings;
import com.lynn.gateway.entity.AlertWebhookEntity;
import com.lynn.gateway.entity.BreakerRuleEntity;
import com.lynn.gateway.entity.BreakerSettingsEntity;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.entity.ModelEntity;
import com.lynn.gateway.entity.TraceHeaderSettingsEntity;
import com.lynn.gateway.entity.TraceRetentionEntity;
import com.lynn.gateway.observability.SessionHeaderExtractor;
import com.lynn.gateway.observability.StoredTraceHeaderSettings;
import com.lynn.gateway.protocol.ProtocolRegistry;
import com.lynn.gateway.repository.AlertWebhookRepository;
import com.lynn.gateway.repository.BreakerRuleRepository;
import com.lynn.gateway.repository.BreakerSettingsRepository;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelRepository;
import com.lynn.gateway.repository.TraceHeaderSettingsRepository;
import com.lynn.gateway.repository.TraceRetentionRepository;
import com.lynn.gateway.routing.FallbackPolicyValidator;
import com.lynn.gateway.upstream.UpstreamOrigin;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 网关脱敏配置快照导出与安全导入服务：
 * <ul>
 *   <li>导出：包含模型目录、定价规则、降级链、熔断配置与自定义规则、渠道路由结构、告警通道结构与 Trace 留存策略；
 *       绝不导出上游明文 apiKey、代理密码、Webhook 完整地址或签名密钥。</li>
 *   <li>导入：支持 {@code dryRun} 预检以及 {@code merge} / {@code skip_existing} 两种合并策略，
 *       单事务原子生效并广播多实例缓存失效，同时自动写入操作审计日志。</li>
 * </ul>
 */
@Service
public class ConfigSnapshotService {
    private static final String MODE_MERGE = "merge";
    private static final String MODE_SKIP_EXISTING = "skip_existing";

    private final ModelRepository models;
    private final ChannelRepository channels;
    private final BreakerSettingsRepository breakerSettingsRepo;
    private final BreakerRuleRepository breakerRulesRepo;
    private final StoredBreakerSettings breakerSource;
    private final AlertWebhookRepository alertWebhooksRepo;
    private final AlertDispatcher alertDispatcher;
    private final TraceRetentionRepository retentionRepo;
    private final TraceHeaderSettingsRepository traceHeaderRepo;
    private final StoredTraceHeaderSettings storedTraceHeaders;
    private final ProtocolRegistry protocols;
    private final ApplicationEventPublisher events;
    private final ClusterBroadcaster broadcaster;
    private final AdminAuditService audit;

    public ConfigSnapshotService(
            ModelRepository models,
            ChannelRepository channels,
            BreakerSettingsRepository breakerSettingsRepo,
            BreakerRuleRepository breakerRulesRepo,
            StoredBreakerSettings breakerSource,
            AlertWebhookRepository alertWebhooksRepo,
            AlertDispatcher alertDispatcher,
            TraceRetentionRepository retentionRepo,
            TraceHeaderSettingsRepository traceHeaderRepo,
            StoredTraceHeaderSettings storedTraceHeaders,
            ProtocolRegistry protocols,
            ApplicationEventPublisher events,
            ClusterBroadcaster broadcaster,
            AdminAuditService audit) {
        this.models = models;
        this.channels = channels;
        this.breakerSettingsRepo = breakerSettingsRepo;
        this.breakerRulesRepo = breakerRulesRepo;
        this.breakerSource = breakerSource;
        this.alertWebhooksRepo = alertWebhooksRepo;
        this.alertDispatcher = alertDispatcher;
        this.retentionRepo = retentionRepo;
        this.traceHeaderRepo = traceHeaderRepo;
        this.storedTraceHeaders = storedTraceHeaders;
        this.protocols = protocols;
        this.events = events;
        this.broadcaster = broadcaster;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public ConfigSnapshot exportSnapshot() {
        List<ChannelEntity> allChannels = channels.findAllByOrderByPriorityDescIdAsc();
        Map<Long, String> channelNameById = new HashMap<>();
        for (ChannelEntity c : allChannels) {
            channelNameById.put(c.getId(), c.getName());
        }

        List<ConfigSnapshot.ModelEntry> modelEntries = models.findAllByOrderByNameAsc().stream().map(m -> {
            ModelPrice p = m.toPrice();
            return new ConfigSnapshot.ModelEntry(
                    m.getName(),
                    p == null ? null : p.inputPrice(),
                    p == null ? null : p.outputPrice(),
                    p == null ? null : p.cacheReadPrice(),
                    p == null ? null : p.cacheWritePrice(),
                    p == null ? null : p.pricingRules(),
                    m.getAliases().stream().sorted().toList(),
                    m.getFallbackModels(),
                    exportFallbackPolicy(m.getFallbackPolicy(), channelNameById));
        }).toList();

        BreakerSettingsBody settingsBody = BreakerSettingsBody.of(breakerSource.current());

        List<ConfigSnapshot.BreakerRuleEntry> ruleEntries = breakerRulesRepo.findAllByOrderByIdAsc().stream()
                .map(r -> {
                    BreakerSettings.CustomRule rule = r.toRule();
                    return new ConfigSnapshot.BreakerRuleEntry(
                            rule.name(),
                            new TreeSet<>(rule.statusCodes()),
                            rule.keyword(),
                            rule.openDuration().toSeconds(),
                            rule.enabled());
                })
                .toList();

        List<ConfigSnapshot.ChannelEntry> channelEntries = allChannels.stream()
                .map(c -> {
                    ChannelSummary s = c.toSummary();
                    return new ConfigSnapshot.ChannelEntry(
                            s.name(),
                            s.protocol(),
                            s.baseUrl(),
                            new LinkedHashMap<>(s.deployments()),
                            s.priority(),
                            s.weight(),
                            s.priceMultiplier(),
                            s.enabled());
                })
                .toList();

        List<ConfigSnapshot.AlertWebhookEntry> webhookEntries = alertWebhooksRepo.findAllByOrderByIdDesc().stream()
                .map(w -> new ConfigSnapshot.AlertWebhookEntry(
                        w.getName(),
                        w.getProvider(),
                        WebhookUrls.mask(w.getUrl()),
                        List.copyOf(w.getEvents()),
                        w.getLowBalanceThreshold(),
                        w.getCooldownSeconds(),
                        w.isEnabled()))
                .toList();

        TraceRetentionEntity retention = retentionRepo.findById(TraceRetentionEntity.ID)
                .orElseGet(TraceRetentionEntity::defaults);
        ConfigSnapshot.TraceRetentionEntry retentionEntry = new ConfigSnapshot.TraceRetentionEntry(
                retention.getPreviewRetentionDays(),
                retention.getLogRetentionDays(),
                retention.isAutoCleanupEnabled());

        return new ConfigSnapshot(
                ConfigSnapshot.CURRENT_VERSION,
                OffsetDateTime.now(ZoneOffset.UTC),
                modelEntries,
                settingsBody,
                ruleEntries,
                channelEntries,
                webhookEntries,
                retentionEntry,
                storedTraceHeaders.current());
    }

    @Transactional
    public ConfigImportResult importSnapshot(ConfigImportRequest req) {
        ConfigSnapshot snap = req.snapshot();
        if (snap.schemaVersion() != ConfigSnapshot.CURRENT_VERSION) {
            throw GatewayException.badRequest("不支持的配置快照版本：" + snap.schemaVersion()
                    + "（当前支持 v" + ConfigSnapshot.CURRENT_VERSION + "）");
        }
        String mode = normalizeMode(req.mode());
        boolean merge = MODE_MERGE.equals(mode);
        boolean dryRun = req.dryRun();
        List<String> warnings = new ArrayList<>();

        // 1. 模型目录（两阶段：先校验/导入基础定价与别名，再校验/写入降级链，允许同快照内前向引用）
        int modelsCreated = 0;
        int modelsUpdated = 0;
        int modelsSkipped = 0;
        Map<String, ModelEntity> existingModels = new HashMap<>();
        for (ModelEntity m : models.findAllByOrderByNameAsc()) {
            existingModels.put(m.getName(), m);
        }
        Set<String> allKnownModelNames = new HashSet<>(existingModels.keySet());
        List<ConfigSnapshot.ModelEntry> modelEntries = snap.models() == null ? List.of() : snap.models();
        for (ConfigSnapshot.ModelEntry entry : modelEntries) {
            String name = requireNonBlank(entry.name(), "model.name");
            allKnownModelNames.add(name);
        }

        Map<String, ModelEntity> savedModels = new LinkedHashMap<>(existingModels);
        for (ConfigSnapshot.ModelEntry entry : modelEntries) {
            String name = entry.name().trim();
            ModelPrice price = validateModelPrice(name, entry);
            Set<String> aliases = cleanAliases(name, entry.aliases());
            ModelEntity existing = existingModels.get(name);
            if (existing == null) {
                modelsCreated++;
                if (!dryRun) {
                    ModelEntity m = new ModelEntity(name);
                    m.price(price);
                    m.replaceAliases(aliases);
                    savedModels.put(name, models.save(m));
                }
            } else if (merge) {
                modelsUpdated++;
                if (!dryRun) {
                    existing.price(price);
                    existing.replaceAliases(aliases);
                    savedModels.put(name, models.save(existing));
                }
            } else {
                modelsSkipped++;
            }
        }

        // 第二阶段：校验并写入模型降级链（禁止自引用、未定义模型及循环依赖）
        Map<String, List<String>> plannedFallbacks = new LinkedHashMap<>();
        for (ModelEntity m : existingModels.values()) {
            plannedFallbacks.put(m.getName(), m.getFallbackModels());
        }
        Map<String, List<String>> toApplyFallbacks = new LinkedHashMap<>();
        for (ConfigSnapshot.ModelEntry entry : modelEntries) {
            String name = entry.name().trim();
            if (!merge && existingModels.containsKey(name)) continue;
            List<String> fallbacks = cleanFallbacks(name, entry.fallbackModels(), allKnownModelNames);
            plannedFallbacks.put(name, fallbacks);
            toApplyFallbacks.put(name, fallbacks);
        }
        verifyNoFallbackCycles(plannedFallbacks);
        if (!dryRun) {
            for (Map.Entry<String, List<String>> e : toApplyFallbacks.entrySet()) {
                ModelEntity target = savedModels.get(e.getKey());
                if (target != null) {
                    target.replaceFallbackModels(e.getValue());
                    models.save(target);
                }
            }
        }

        // 2. 全局熔断与软降级设置
        boolean breakerSettingsUpdated = false;
        if (snap.breakerSettings() != null) {
            validateBreakerSettings(snap.breakerSettings());
            breakerSettingsUpdated = true;
            if (!dryRun) {
                breakerSettingsRepo.save(BreakerSettingsEntity.of(snap.breakerSettings().toSettings()));
            }
        }

        // 3. 自定义熔断规则（按名称匹配）
        int rulesCreated = 0;
        int rulesUpdated = 0;
        int rulesSkipped = 0;
        Map<String, BreakerRuleEntity> existingRules = new HashMap<>();
        for (BreakerRuleEntity r : breakerRulesRepo.findAllByOrderByIdAsc()) {
            existingRules.put(r.toRule().name(), r);
        }
        List<ConfigSnapshot.BreakerRuleEntry> ruleEntries = snap.breakerRules() == null ? List.of() : snap.breakerRules();
        for (ConfigSnapshot.BreakerRuleEntry entry : ruleEntries) {
            String name = requireNonBlank(entry.name(), "breakerRule.name");
            Set<Integer> codes = new TreeSet<>(entry.statusCodes() == null ? List.of() : entry.statusCodes());
            String keyword = entry.keyword() == null || entry.keyword().isBlank() ? null : entry.keyword().trim();
            if (codes.isEmpty() && keyword == null) {
                throw GatewayException.badRequest("熔断规则「" + name + "」至少需要配置状态码或错误关键词");
            }
            if (entry.openSeconds() <= 0) {
                throw GatewayException.badRequest("熔断规则「" + name + "」的熔断时长必须大于 0");
            }
            BreakerRuleEntity existing = existingRules.get(name);
            if (existing == null) {
                rulesCreated++;
                if (!dryRun) {
                    breakerRulesRepo.save(new BreakerRuleEntity(
                            name, codes, keyword, Duration.ofSeconds(entry.openSeconds()), entry.enabled()));
                }
            } else if (merge) {
                rulesUpdated++;
                if (!dryRun) {
                    existing.update(name, codes, keyword, Duration.ofSeconds(entry.openSeconds()), entry.enabled());
                    breakerRulesRepo.save(existing);
                }
            } else {
                rulesSkipped++;
            }
        }

        // 4. 渠道结构（按名称匹配已有渠道更新非敏感路由结构，保留原加密 apiKey 与代理凭据；不存在的渠道因无密钥跳过并提示）
        int channelsUpdated = 0;
        int channelsSkipped = 0;
        Map<String, ChannelEntity> existingChannels = new HashMap<>();
        Map<String, Map<String, String>> plannedDeploymentsByName = new HashMap<>();
        for (ChannelEntity c : channels.findAllByOrderByPriorityDescIdAsc()) {
            existingChannels.put(c.getName(), c);
            plannedDeploymentsByName.put(c.getName(), c.getDeployments());
        }
        List<ConfigSnapshot.ChannelEntry> channelEntries = snap.channels() == null ? List.of() : snap.channels();
        for (ConfigSnapshot.ChannelEntry entry : channelEntries) {
            String name = requireNonBlank(entry.name(), "channel.name");
            String proto = protocols.require(entry.protocol()).id();
            String baseUrl = requireHttpUrl(entry.baseUrl(), "渠道「" + name + "」的 baseUrl");
            Map<String, String> deployments = validateDeployments(name, entry.deployments(), allKnownModelNames);
            BigDecimal mult = entry.priceMultiplier() == null ? BigDecimal.ONE : entry.priceMultiplier();
            if (mult.signum() < 0) {
                throw GatewayException.badRequest("渠道「" + name + "」的计费倍率不能为负数");
            }
            ChannelEntity existing = existingChannels.get(name);
            if (existing == null) {
                channelsSkipped++;
                warnings.add("渠道「" + name + "」在当前环境不存在，且快照不含明文上游 Key，已跳过（请到渠道页手动补充 Key 创建）");
            } else if (merge && !UpstreamOrigin.same(existing.toSummary().baseUrl(), baseUrl)) {
                channelsSkipped++;
                warnings.add("渠道「" + name + "」在快照里的主机与当前不同，为避免把现有上游 Key 发到新地址已跳过（请到渠道页修改地址并重填 Key）");
            } else if (merge) {
                channelsUpdated++;
                plannedDeploymentsByName.put(name, deployments);
                if (!dryRun) {
                    existing.configure(name, proto, baseUrl.replaceAll("/+$", ""), existing.getProxyUrl(),
                            deployments, entry.priority(), Math.max(1, entry.weight()), mult, entry.enabled());
                    channels.save(existing);
                }
            } else {
                channelsSkipped++;
            }
        }

        // 4b. 在渠道部署同步完成后，解析并写入模型的自定义降级路径（按渠道名反查目标环境 channelId）
        Map<String, FallbackPolicyValidator.ChannelInfo> channelInfoByName = new HashMap<>();
        Map<Long, FallbackPolicyValidator.ChannelInfo> channelInfoById = new HashMap<>();
        for (ChannelEntity c : existingChannels.values()) {
            Map<String, String> deps = plannedDeploymentsByName.getOrDefault(c.getName(), c.getDeployments());
            FallbackPolicyValidator.ChannelInfo info = new FallbackPolicyValidator.ChannelInfo(c.getId(), c.getName(), deps);
            channelInfoByName.put(c.getName(), info);
            channelInfoById.put(c.getId(), info);
        }
        for (ConfigSnapshot.ModelEntry entry : modelEntries) {
            String name = entry.name().trim();
            if (!merge && existingModels.containsKey(name)) continue;
            if (entry.fallbackPolicy() == null) continue;
            FallbackPolicy resolved = importFallbackPolicy(
                    name, entry.fallbackPolicy(), allKnownModelNames, channelInfoByName, channelInfoById, warnings);
            if (!dryRun && resolved != null) {
                ModelEntity target = savedModels.get(name);
                if (target != null) {
                    target.replaceFallbackPolicy(resolved);
                    models.save(target);
                }
            }
        }

        // 5. 告警通道（按名称匹配；新建不带签名密钥，更新保留原加密签名密钥）
        int webhooksCreated = 0;
        int webhooksUpdated = 0;
        int webhooksSkipped = 0;
        Map<String, AlertWebhookEntity> existingWebhooks = new HashMap<>();
        for (AlertWebhookEntity w : alertWebhooksRepo.findAllByOrderByIdDesc()) {
            existingWebhooks.put(w.getName(), w);
        }
        List<ConfigSnapshot.AlertWebhookEntry> webhookEntries = snap.alertWebhooks() == null ? List.of() : snap.alertWebhooks();
        for (ConfigSnapshot.AlertWebhookEntry entry : webhookEntries) {
            String name = requireNonBlank(entry.name(), "alertWebhook.name");
            String provider = AlertProvider.fromCode(entry.provider()).code();
            List<String> validEvents = validateEvents(entry.events());
            BigDecimal threshold = entry.lowBalanceThreshold() == null
                    ? new BigDecimal("5.000000") : entry.lowBalanceThreshold();
            int cooldown = Math.max(0, entry.cooldownSeconds());
            AlertWebhookEntity existing = existingWebhooks.get(name);
            if (existing == null && WebhookUrls.isMasked(entry.url())) {
                webhooksSkipped++;
                warnings.add("告警通道「" + name + "」在当前环境不存在，且快照不含完整地址，已跳过（请到告警页手动创建）");
                continue;
            }
            String url = WebhookUrls.resolve(entry.url(), existing == null ? null : existing.getUrl());
            if (existing == null) {
                webhooksCreated++;
                warnings.add("告警通道「" + name + "」已新建（快照不含签名密钥，如启用了验签请手动补填）");
                if (!dryRun) {
                    alertWebhooksRepo.save(new AlertWebhookEntity(
                            name, provider, url, null, validEvents, threshold, cooldown, entry.enabled()));
                }
            } else if (merge) {
                webhooksUpdated++;
                if (!dryRun) {
                    existing.update(name, provider, url, null, false, validEvents, threshold, cooldown, entry.enabled());
                    alertWebhooksRepo.save(existing);
                }
            } else {
                webhooksSkipped++;
            }
        }

        // 6. Trace 留存策略
        boolean retentionUpdated = false;
        if (snap.traceRetention() != null) {
            ConfigSnapshot.TraceRetentionEntry tr = snap.traceRetention();
            if (tr.previewRetentionDays() != null && tr.logRetentionDays() != null
                    && tr.previewRetentionDays() > tr.logRetentionDays()) {
                throw GatewayException.badRequest("请求快照保留天数不能大于完整 Trace 保留天数");
            }
            retentionUpdated = true;
            if (!dryRun) {
                TraceRetentionEntity entity = retentionRepo.findById(TraceRetentionEntity.ID)
                        .orElseGet(TraceRetentionEntity::defaults);
                entity.updatePolicy(tr.previewRetentionDays(), tr.logRetentionDays(), tr.autoCleanupEnabled());
                retentionRepo.save(entity);
            }
        }

        // 6b. 自定义 Session Header 与扩展标签配置
        boolean traceHeadersUpdated = false;
        if (snap.traceHeaderSettings() != null) {
            TraceHeaderSettings normalizedHeaders = SessionHeaderExtractor.validateAndNormalize(snap.traceHeaderSettings());
            traceHeadersUpdated = true;
            if (!dryRun) {
                TraceHeaderSettingsEntity entity = traceHeaderRepo.findById(TraceHeaderSettingsEntity.ID)
                        .orElseGet(TraceHeaderSettingsEntity::defaults);
                entity.update(normalizedHeaders);
                traceHeaderRepo.save(entity);
            }
        }

        ConfigImportResult result = new ConfigImportResult(
                dryRun, mode,
                modelsCreated, modelsUpdated, modelsSkipped,
                breakerSettingsUpdated,
                rulesCreated, rulesUpdated, rulesSkipped,
                channelsUpdated, channelsSkipped,
                webhooksCreated, webhooksUpdated, webhooksSkipped,
                retentionUpdated,
                List.copyOf(warnings));

        if (!dryRun) {
            if (modelsCreated > 0 || modelsUpdated > 0) {
                events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.MODELS));
            }
            if (channelsUpdated > 0) {
                events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.CHANNELS));
            }
            if (breakerSettingsUpdated || rulesCreated > 0 || rulesUpdated > 0) {
                breakerSource.reload();
                broadcaster.publish(ClusterEvent.BREAKER_SETTINGS);
            }
            if (webhooksCreated > 0 || webhooksUpdated > 0) {
                alertDispatcher.evictLocalCache();
                broadcaster.publish(ClusterEvent.ALERT_WEBHOOKS);
            }
            if (traceHeadersUpdated) {
                storedTraceHeaders.reload();
                broadcaster.publish(ClusterEvent.TRACE_HEADERS);
            }
            String summary = String.format(
                    "导入配置快照（%s）：模型 +%d/~%d，规则 +%d/~%d，渠道 ~%d，告警 +%d/~%d",
                    mode, modelsCreated, modelsUpdated, rulesCreated, rulesUpdated,
                    channelsUpdated, webhooksCreated, webhooksUpdated);
            audit.record("config.import", "config", "snapshot-v" + snap.schemaVersion(), summary, null, result);
        }

        return result;
    }

    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) return MODE_MERGE;
        String m = raw.trim().toLowerCase();
        if (!MODE_MERGE.equals(m) && !MODE_SKIP_EXISTING.equals(m)) {
            throw GatewayException.badRequest("mode must be 'merge' or 'skip_existing'");
        }
        return m;
    }

    private static String requireNonBlank(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw GatewayException.badRequest(field + " 不能为空");
        }
        return raw.trim();
    }

    private static String requireHttpUrl(String raw, String label) {
        String trimmed = raw == null ? "" : raw.trim();
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getHost().isBlank()) {
                throw GatewayException.badRequest(label + " 必须是合法的 HTTP 或 HTTPS 地址");
            }
            return trimmed;
        } catch (IllegalArgumentException e) {
            throw GatewayException.badRequest(label + " 格式不合法");
        }
    }

    private static ModelPrice validateModelPrice(String name, ConfigSnapshot.ModelEntry e) {
        PricingRules normalizedRules = PricingRulesValidator.validateAndNormalize(e.pricingRules());
        boolean hasRules = normalizedRules != null && !normalizedRules.hasNoRules();
        boolean allBaseNull = e.inputPrice() == null && e.outputPrice() == null
                && e.cacheReadPrice() == null && e.cacheWritePrice() == null;
        if (allBaseNull && !hasRules) return null;
        if (!allBaseNull && (e.inputPrice() == null || e.outputPrice() == null)) {
            throw GatewayException.badRequest("模型「" + name + "」需同时提供 inputPrice 与 outputPrice");
        }
        BigDecimal in = e.inputPrice();
        BigDecimal out = e.outputPrice();
        BigDecimal cr = e.cacheReadPrice() == null ? BigDecimal.ZERO : e.cacheReadPrice();
        BigDecimal cw = e.cacheWritePrice() == null ? BigDecimal.ZERO : e.cacheWritePrice();
        if (in == null && normalizedRules.hasLengthTiers()) {
            PricingRules.LengthTier first = normalizedRules.lengthTiers().getFirst();
            in = first.inputPrice();
            out = first.outputPrice();
            cr = first.cacheReadPrice();
            cw = first.cacheWritePrice();
        }
        return new ModelPrice(name, in, out, cr, cw, hasRules ? normalizedRules : null);
    }

    private static Set<String> cleanAliases(String name, List<String> raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null) return out;
        for (String a : raw) {
            if (a == null) continue;
            String trimmed = a.trim();
            if (!trimmed.isEmpty() && !trimmed.equals(name)) out.add(trimmed);
        }
        return out;
    }

    private static List<String> cleanFallbacks(String name, List<String> raw, Set<String> allKnown) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String item : raw) {
            if (item == null) continue;
            String target = item.trim();
            if (target.isEmpty() || !seen.add(target)) continue;
            if (target.equals(name)) {
                throw GatewayException.badRequest("模型「" + name + "」的降级链不能引用自身");
            }
            if (!allKnown.contains(target)) {
                throw GatewayException.badRequest("模型「" + name + "」的降级目标不存在：" + target);
            }
            out.add(target);
        }
        return List.copyOf(out);
    }

    private static void verifyNoFallbackCycles(Map<String, List<String>> graph) {
        Set<String> visiting = new HashSet<>();
        Set<String> visited = new HashSet<>();
        for (String node : graph.keySet()) {
            if (!visited.contains(node)) {
                dfsCheckCycle(node, graph, visiting, visited);
            }
        }
    }

    private static void dfsCheckCycle(String node, Map<String, List<String>> graph,
                                      Set<String> visiting, Set<String> visited) {
        visiting.add(node);
        for (String next : graph.getOrDefault(node, List.of())) {
            if (visiting.contains(next)) {
                throw GatewayException.badRequest("模型降级链存在循环引用：" + node + " -> " + next);
            }
            if (!visited.contains(next)) {
                dfsCheckCycle(next, graph, visiting, visited);
            }
        }
        visiting.remove(node);
        visited.add(node);
    }

    private static void validateBreakerSettings(BreakerSettingsBody body) {
        if (body.minimumCalls() > body.windowSize()) {
            throw GatewayException.badRequest("breakerSettings.minimumCalls 不能大于 windowSize");
        }
        if (body.slowRouting() != null && body.slowRouting().minimumCalls() > body.slowRouting().windowSize()) {
            throw GatewayException.badRequest("slowRouting.minimumCalls 不能大于 windowSize");
        }
    }

    private static Map<String, String> validateDeployments(String channelName, Map<String, String> raw, Set<String> knownModels) {
        if (raw == null || raw.isEmpty()) {
            throw GatewayException.badRequest("渠道「" + channelName + "」至少需要配置一个模型映射");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : raw.entrySet()) {
            String ext = e.getKey() == null ? "" : e.getKey().trim();
            if (ext.isEmpty()) continue;
            if (!knownModels.contains(ext)) {
                throw GatewayException.badRequest("渠道「" + channelName + "」引用的模型不存在：" + ext);
            }
            String up = e.getValue() == null || e.getValue().isBlank() ? ext : e.getValue().trim();
            out.put(ext, up);
        }
        return out;
    }

    private static List<String> validateEvents(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            throw GatewayException.badRequest("告警通道至少需订阅一个事件");
        }
        Set<String> valid = new LinkedHashSet<>();
        for (String ev : raw) {
            valid.add(AlertEventType.fromCode(ev).code());
        }
        return List.copyOf(valid);
    }

    private static ConfigSnapshot.FallbackPolicyEntry exportFallbackPolicy(
            FallbackPolicy policy, Map<Long, String> channelNameById) {
        if (policy == null) return null;
        List<ConfigSnapshot.FallbackStepEntry> steps = new ArrayList<>();
        for (FallbackPolicy.Step step : policy.resolvedSteps()) {
            String chName = step.channelId() == null ? null : channelNameById.get(step.channelId());
            steps.add(new ConfigSnapshot.FallbackStepEntry(
                    step.model(), chName, step.ignoreBreaker(), step.triggers()));
        }
        return new ConfigSnapshot.FallbackPolicyEntry(
                policy.enabled(), policy.defaultTriggers(), List.copyOf(steps), policy.shouldSanitizeOnFallback());
    }

    private static FallbackPolicy importFallbackPolicy(
            String modelName,
            ConfigSnapshot.FallbackPolicyEntry entry,
            Set<String> knownModels,
            Map<String, FallbackPolicyValidator.ChannelInfo> channelInfoByName,
            Map<Long, FallbackPolicyValidator.ChannelInfo> channelInfoById,
            List<String> warnings) {
        List<ConfigSnapshot.FallbackStepEntry> rawSteps = entry.steps() == null ? List.of() : entry.steps();
        List<FallbackPolicy.Step> resolvedSteps = new ArrayList<>(rawSteps.size());
        for (ConfigSnapshot.FallbackStepEntry step : rawSteps) {
            if (step == null) continue;
            Long channelId = null;
            if (step.channelName() != null && !step.channelName().isBlank()) {
                FallbackPolicyValidator.ChannelInfo info = channelInfoByName.get(step.channelName().trim());
                if (info == null) {
                    warnings.add("模型「" + modelName + "」的自定义降级路径引用了当前环境不存在的渠道「"
                            + step.channelName() + "」，已跳过导入该模型的自定义降级路径");
                    return null;
                }
                channelId = info.id();
            }
            resolvedSteps.add(new FallbackPolicy.Step(step.model(), channelId, step.ignoreBreaker(), step.triggers()));
        }
        FallbackPolicy candidate = new FallbackPolicy(
                entry.enabled(), entry.defaultTriggers(), resolvedSteps, entry.sanitizeOnFallback());
        return FallbackPolicyValidator.validateAndNormalize(candidate, knownModels::contains, channelInfoById::get);
    }
}
