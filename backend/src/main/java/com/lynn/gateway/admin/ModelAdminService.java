package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ModelRequest;
import com.lynn.gateway.billing.PricingRulesValidator;
import com.lynn.gateway.catalog.CatalogChangedEvent;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.CatalogModel;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.PricingRules;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.entity.ModelEntity;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelRepository;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 对外模型目录：统一名、价格（含进阶定价规则）、别名，以及每个模型由哪些渠道提供。 */
@Service
public class ModelAdminService {
    private final ModelRepository models;
    private final ChannelRepository channels;
    private final ApplicationEventPublisher events;

    public ModelAdminService(ModelRepository models, ChannelRepository channels, ApplicationEventPublisher events) {
        this.models = models;
        this.channels = channels;
        this.events = events;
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
                    byModel.getOrDefault(m.getName(), List.of()));
        }).toList();
    }

    /** 新建或整体更新一个模型（名字不能改）。 */
    @Transactional
    public void put(ModelRequest req) {
        String name = req.name().trim();
        ModelEntity model = models.findById(name).orElseGet(() -> new ModelEntity(name));
        model.price(price(name, req));
        model.replaceAliases(aliases(name, req.aliases()));
        models.save(model);
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.MODELS));
    }

    /** 还有渠道在提供这个模型时不能删，先从渠道里去掉。 */
    @Transactional
    public void delete(String name) {
        List<String> users = channels.findAllByOrderByPriorityDescIdAsc().stream()
                .filter(c -> c.getDeployments().containsKey(name)).map(ChannelEntity::getName).toList();
        if (!users.isEmpty()) {
            throw new GatewayException(409, "conflict", "model " + name + " is still served by channels " + users);
        }
        models.deleteById(name);
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.MODELS));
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
}
