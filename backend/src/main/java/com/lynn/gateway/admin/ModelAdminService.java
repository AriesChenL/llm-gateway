package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ApplyOfficialPricingRequest;
import com.lynn.gateway.admin.dto.ApplyOfficialPricingResult;
import com.lynn.gateway.admin.dto.ModelFallbackPolicyRequest;
import com.lynn.gateway.admin.dto.ModelRequest;
import com.lynn.gateway.admin.dto.OfficialModelPrice;
import com.lynn.gateway.admin.dto.OfficialPricingCatalogView;
import com.lynn.gateway.audit.AdminAuditService;
import com.lynn.gateway.billing.PricingRulesValidator;
import com.lynn.gateway.catalog.CatalogChangedEvent;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.CatalogModel;
import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.PricingRules;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.entity.ModelEntity;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelRepository;
import com.lynn.gateway.routing.FallbackPolicyValidator;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 对外模型目录：统一名、价格（含进阶定价规则）、别名，以及每个模型由哪些渠道提供。 */
@Service
public class ModelAdminService {
    private final ModelRepository models;
    private final ChannelRepository channels;
    private final ApplicationEventPublisher events;
    private final OfficialPricingCatalog officialPricing;
    private final AdminAuditService audit;

    public ModelAdminService(ModelRepository models, ChannelRepository channels, ApplicationEventPublisher events) {
        this(models, channels, events, new OfficialPricingCatalog(), AdminAuditService.NOOP);
    }

    public ModelAdminService(ModelRepository models, ChannelRepository channels, ApplicationEventPublisher events,
                             OfficialPricingCatalog officialPricing) {
        this(models, channels, events, officialPricing, AdminAuditService.NOOP);
    }

    @Autowired
    public ModelAdminService(ModelRepository models, ChannelRepository channels, ApplicationEventPublisher events,
                             OfficialPricingCatalog officialPricing, AdminAuditService audit) {
        this.models = models;
        this.channels = channels;
        this.events = events;
        this.officialPricing = officialPricing;
        this.audit = audit == null ? AdminAuditService.NOOP : audit;
    }

    @Transactional(readOnly = true)
    public List<CatalogModel> list() {
        Map<String, List<CatalogModel.Deployment>> byModel = new HashMap<>();
        for (ChannelEntity c : channels.findAllByOrderByPriorityDescIdAsc()) {
            c.getDeployments().forEach((model, upstream) -> byModel.computeIfAbsent(model, _ -> new ArrayList<>())
                    .add(new CatalogModel.Deployment(c.getId(), c.getName(), upstream, c.isEnabled())));
        }
        return models.findAllByOrderByNameAsc().stream().map(m -> {
            ModelPrice p = m.toPrice();
            return new CatalogModel(
                    m.getName(),
                    p == null ? null : p.inputPrice(),
                    p == null ? null : p.outputPrice(),
                    p == null ? null : p.cacheReadPrice(),
                    p == null ? null : p.cacheWritePrice(),
                    p == null ? null : p.pricingRules(),
                    m.getAliases().stream().sorted().toList(),
                    m.getFallbackModels(),
                    m.getFallbackPolicy(),
                    byModel.getOrDefault(m.getName(), List.of()));
        }).toList();
    }

    /** 新建或整体更新一个模型（名字不能改）。 */
    @Transactional
    public void put(ModelRequest req) {
        String name = req.name().trim();
        Optional<ModelEntity> existingOpt = models.findById(name);
        Map<String, Object> before = existingOpt.map(ModelAdminService::modelSnapshot).orElse(null);
        ModelEntity model = existingOpt.orElseGet(() -> new ModelEntity(name));
        model.price(price(name, req));
        model.replaceAliases(aliases(name, req.aliases()));
        if (req.fallbackModels() != null) {
            model.replaceFallbackModels(validateFallbacks(name, req.fallbackModels()));
        }
        if (req.fallbackPolicy() != null) {
            model.replaceFallbackPolicy(validateFallbackPolicy(name, req.fallbackPolicy()));
        }
        models.save(model);
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.MODELS));
        audit.record("model.put", "model", name,
                (before == null ? "新增模型「" : "更新模型「") + name + "」",
                before, modelSnapshot(model));
    }

    /** 单独更新或清空指定模型的自定义降级路径策略（传入 {@code fallbackPolicy = null} 表示清空回退默认路由）。 */
    @Transactional
    public void putFallbackPolicy(ModelFallbackPolicyRequest req) {
        String name = req.model().trim();
        ModelEntity model = models.findById(name)
                .orElseThrow(() -> GatewayException.notFound("model " + name + " not found"));
        Map<String, Object> before = modelSnapshot(model);
        FallbackPolicy validated = req.fallbackPolicy() == null
                ? null
                : validateFallbackPolicy(name, req.fallbackPolicy());
        model.replaceFallbackPolicy(validated);
        models.save(model);
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.MODELS));
        String summary = validated == null
                ? "清空模型「" + name + "」自定义降级路径"
                : String.format("更新模型「%s」自定义降级路径（%s，共 %d 步）",
                        name, validated.enabled() ? "已启用" : "已停用", validated.resolvedSteps().size());
        audit.record("model.fallback_policy", "model", name, summary, before, modelSnapshot(model));
    }

    /** 还有渠道在提供这个模型、或被其他模型的降级链引用时不能删。 */
    @Transactional
    public void delete(String name) {
        List<String> users = channels.findAllByOrderByPriorityDescIdAsc().stream()
                .filter(c -> c.getDeployments().containsKey(name)).map(ChannelEntity::getName).toList();
        if (!users.isEmpty()) {
            throw new GatewayException(409, "conflict", "model " + name + " is still served by channels " + users);
        }
        List<String> referrers = models.findAllByOrderByNameAsc().stream()
                .filter(m -> !m.getName().equals(name) && referencesModel(m, name))
                .map(ModelEntity::getName).toList();
        if (!referrers.isEmpty()) {
            throw new GatewayException(409, "conflict",
                    "model " + name + " is still referenced in fallback chains of " + referrers);
        }
        Map<String, Object> before = models.findById(name).map(ModelAdminService::modelSnapshot).orElse(null);
        models.deleteById(name);
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.MODELS));
        audit.record("model.delete", "model", name, "删除模型「" + name + "」", before, null);
    }

    /** 返回统一模型标价库（实时同步 OpenRouter 标价）。 */
    public OfficialPricingCatalogView officialPricing(boolean forceRefresh) {
        return officialPricing.catalog(forceRefresh);
    }

    /**
     * 一键套用官方价格：支持按所选官方模型批量导入/更新，或自动扫描现有目录为已匹配模型补全官方价。
     * 整个操作在单事务内完成，最后统一发布一次目录变更事件刷新缓存与集群节点。
     */
    @Transactional
    public ApplyOfficialPricingResult applyOfficialPricing(ApplyOfficialPricingRequest req) {
        List<String> requested = req.models() == null
                ? List.of()
                : req.models().stream().filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (requested.isEmpty() && !req.syncExistingCatalog()) {
            throw GatewayException.badRequest("请至少选择一个官方模型，或开启同步已有目录模式");
        }

        int created = 0;
        int updated = 0;
        int skipped = 0;
        List<String> appliedModels = new ArrayList<>();
        List<String> skippedModels = new ArrayList<>();

        if (requested.isEmpty()) {
            for (ModelEntity entity : models.findAllByOrderByNameAsc()) {
                if (entity.toPrice() != null && !req.overwriteExisting()) {
                    skipped++;
                    skippedModels.add(entity.getName());
                    continue;
                }
                Optional<OfficialModelPrice> matched = officialPricing.match(entity.getName());
                if (matched.isEmpty()) {
                    skipped++;
                    skippedModels.add(entity.getName());
                    continue;
                }
                entity.price(toModelPrice(entity.getName(), matched.get()));
                models.save(entity);
                updated++;
                appliedModels.add(entity.getName());
            }
        } else {
            Set<String> uniqueNames = new LinkedHashSet<>(requested);
            for (String target : uniqueNames) {
                OfficialModelPrice official = officialPricing.findByOfficialName(target)
                        .orElseThrow(() -> GatewayException.badRequest("unknown official model: " + target));
                Optional<ModelEntity> existing = models.findById(official.name());
                if (existing.isPresent() && existing.get().toPrice() != null && !req.overwriteExisting()) {
                    skipped++;
                    skippedModels.add(official.name());
                    continue;
                }
                ModelEntity entity = existing.orElseGet(() -> new ModelEntity(official.name()));
                entity.price(toModelPrice(official.name(), official));
                if (req.includeAliases() && !official.aliases().isEmpty()) {
                    entity.replaceAliases(mergeSafeAliases(official.name(), entity.getAliases(), official.aliases()));
                }
                models.save(entity);
                if (existing.isEmpty()) created++;
                else updated++;
                appliedModels.add(official.name());
            }
        }

        ApplyOfficialPricingResult res = new ApplyOfficialPricingResult(
                created, updated, skipped, List.copyOf(appliedModels), List.copyOf(skippedModels));
        if (created + updated > 0) {
            events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.MODELS));
            audit.record("model.apply_official_pricing", "model", "batch",
                    String.format("批量套用官方标价：新增 %d，更新 %d，跳过 %d", created, updated, skipped),
                    null, res);
        }
        return res;
    }

    private static Map<String, Object> modelSnapshot(ModelEntity m) {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("name", m.getName());
        ModelPrice p = m.toPrice();
        if (p != null) {
            snap.put("inputPrice", p.inputPrice());
            snap.put("outputPrice", p.outputPrice());
            snap.put("cacheReadPrice", p.cacheReadPrice());
            snap.put("cacheWritePrice", p.cacheWritePrice());
            snap.put("pricingRules", p.pricingRules());
        }
        snap.put("aliases", m.getAliases().stream().sorted().toList());
        snap.put("fallbackModels", m.getFallbackModels());
        if (m.getFallbackPolicy() != null) {
            snap.put("fallbackPolicy", m.getFallbackPolicy());
        }
        return snap;
    }

    private static ModelPrice toModelPrice(String modelName, OfficialModelPrice official) {
        PricingRules rules = official.pricingRules();
        if (rules != null && rules.hasLengthTiers()) {
            PricingRules.LengthTier first = rules.lengthTiers().getFirst();
            return new ModelPrice(modelName, first.inputPrice(), first.outputPrice(),
                    first.cacheReadPrice(), first.cacheWritePrice(), rules);
        }
        return new ModelPrice(modelName, official.inputPrice(), official.outputPrice(),
                official.cacheReadPrice(), official.cacheWritePrice(), rules);
    }

    /** 批量应用官方别名时跳过已被占用或与模型重名的条目，避免中断整批导入。 */
    private Set<String> mergeSafeAliases(String modelName, Set<String> current, List<String> additions) {
        Set<String> merged = new LinkedHashSet<>(current);
        for (String raw : additions) {
            String alias = raw.trim();
            if (alias.isEmpty() || alias.equals(modelName) || merged.contains(alias)) continue;
            if (models.existsById(alias)) continue;
            if (models.findModelByAlias(alias).filter(owner -> !owner.equals(modelName)).isPresent()) continue;
            merged.add(alias);
        }
        return merged;
    }

    private static ModelPrice price(String name, ModelRequest req) {
        PricingRules rules = PricingRulesValidator.validateAndNormalize(req.pricingRules());

        // 开启长度阶梯时，自动以第 1 档单价同步落入基础 4 列，无需强求外层再重复传参
        if (rules != null && rules.hasLengthTiers()) {
            PricingRules.LengthTier first = rules.lengthTiers().getFirst();
            return new ModelPrice(
                    name,
                    first.inputPrice(),
                    first.outputPrice(),
                    first.cacheReadPrice(),
                    first.cacheWritePrice(),
                    rules);
        }

        List<BigDecimal> prices = Stream.of(
                req.inputPrice(), req.outputPrice(), req.cacheReadPrice(), req.cacheWritePrice()).toList();
        long given = prices.stream().filter(Objects::nonNull).count();
        if (given == 0) {
            if (rules != null && rules.hasTimeWindows()) {
                throw GatewayException.badRequest("配置分时峰谷定价时必须同时填写基础 4 项单价（或开启上下文长度阶梯）");
            }
            return null;
        }
        if (given != prices.size()) {
            throw GatewayException.badRequest("give all four prices, or none to leave the model unpriced");
        }
        return new ModelPrice(
                name, req.inputPrice(), req.outputPrice(), req.cacheReadPrice(), req.cacheWritePrice(), rules);
    }

    /** 别名不能为空、不能等于任何模型名、不能已经属于别的模型。 */
    private Set<String> aliases(String name, List<String> requested) {
        Set<String> result = new LinkedHashSet<>();
        for (String raw : requested == null ? List.<String>of() : requested) {
            String alias = raw.trim();
            if (alias.isEmpty()) throw GatewayException.badRequest("alias must not be blank");
            if (alias.equals(name) || models.existsById(alias)) {
                throw GatewayException.badRequest("alias " + alias + " is already a model name");
            }
            models.findModelByAlias(alias).filter(owner -> !owner.equals(name)).ifPresent(owner -> {
                throw GatewayException.badRequest("alias " + alias + " already belongs to model " + owner);
            });
            result.add(alias);
        }
        return result;
    }

    /** 校验跨模型降级链：去重保序、不能指向自身、目标模型必须在目录中、不允许形成环路。 */
    private List<String> validateFallbacks(String name, List<String> requested) {
        Set<String> deduped = new LinkedHashSet<>();
        for (String raw : requested) {
            if (raw == null) continue;
            String target = raw.trim();
            if (target.isEmpty()) continue;
            if (target.equals(name)) {
                throw GatewayException.badRequest("fallback model cannot reference itself: " + name);
            }
            if (!models.existsById(target)) {
                throw GatewayException.badRequest("fallback model does not exist in catalog: " + target);
            }
            deduped.add(target);
        }
        if (deduped.isEmpty()) return List.of();
        Map<String, List<String>> graph = new HashMap<>();
        for (ModelEntity m : models.findAllByOrderByNameAsc()) {
            graph.put(m.getName(), m.getFallbackModels());
        }
        graph.put(name, List.copyOf(deduped));
        if (reachesSelf(name, graph)) {
            throw GatewayException.badRequest("fallback chain contains a cycle involving " + name);
        }
        return List.copyOf(deduped);
    }

    private static boolean reachesSelf(String start, Map<String, List<String>> graph) {
        Set<String> visited = new LinkedHashSet<>();
        List<String> queue = new ArrayList<>(graph.getOrDefault(start, List.of()));
        for (int i = 0; i < queue.size(); i++) {
            String cur = queue.get(i);
            if (cur.equals(start)) return true;
            if (visited.add(cur)) {
                queue.addAll(graph.getOrDefault(cur, List.of()));
            }
        }
        return false;
    }

    private FallbackPolicy validateFallbackPolicy(String currentModelName, FallbackPolicy policy) {
        Map<Long, FallbackPolicyValidator.ChannelInfo> channelMap = new HashMap<>();
        for (ChannelEntity c : channels.findAllByOrderByPriorityDescIdAsc()) {
            channelMap.put(c.getId(), new FallbackPolicyValidator.ChannelInfo(
                    c.getId(), c.getName(), c.getDeployments()));
        }
        return FallbackPolicyValidator.validateAndNormalize(
                policy,
                m -> m.equals(currentModelName) || models.existsById(m),
                channelMap::get);
    }

    private static boolean referencesModel(ModelEntity entity, String targetModel) {
        if (entity.getFallbackModels().contains(targetModel)) return true;
        FallbackPolicy policy = entity.getFallbackPolicy();
        if (policy == null) return false;
        return policy.resolvedSteps().stream().anyMatch(s -> targetModel.equals(s.model()));
    }
}
