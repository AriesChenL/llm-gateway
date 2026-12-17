package com.lynn.gateway.entity;

import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.PricingRules;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 对外模型目录的一项：统一的对外模型名、基础价格（美元 / 百万 token，可为空）、进阶定价规则和客户端别名。 */
@Entity
@Table(name = "models")
public class ModelEntity {
    @Id
    private String name;
    private BigDecimal inputPrice;
    private BigDecimal outputPrice;
    private BigDecimal cacheReadPrice;
    private BigDecimal cacheWritePrice;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "pricing_rules")
    private PricingRules pricingRules;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "fallback_models")
    private List<String> fallbackModels = new ArrayList<>();
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "fallback_policy")
    private FallbackPolicy fallbackPolicy;
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "model_aliases", joinColumns = @JoinColumn(name = "model"))
    @Column(name = "alias")
    private final Set<String> aliases = new TreeSet<>();

    protected ModelEntity() {}

    public ModelEntity(String name) {
        this.name = name;
    }

    public String getName() { return name; }

    public PricingRules getPricingRules() { return pricingRules; }

    public List<String> getFallbackModels() {
        return fallbackModels == null ? List.of() : List.copyOf(fallbackModels);
    }

    public FallbackPolicy getFallbackPolicy() {
        return fallbackPolicy;
    }

    public Set<String> getAliases() { return Set.copyOf(aliases); }

    /**
     * 更新价格与进阶规则；传入 {@code null} 表示未定价。
     * 配置了上下文长度阶梯时，自动将第 1 档单价同步落入基础 4 列，确保旧视图与统计无缝兼容。
     */
    public void price(ModelPrice p) {
        if (p == null) {
            this.inputPrice = null;
            this.outputPrice = null;
            this.cacheReadPrice = null;
            this.cacheWritePrice = null;
            this.pricingRules = null;
            return;
        }
        PricingRules rules = p.pricingRules();
        if (rules != null && rules.hasNoRules()) {
            rules = null;
        }
        if (rules != null && rules.hasLengthTiers()) {
            PricingRules.LengthTier first = rules.lengthTiers().getFirst();
            this.inputPrice = first.inputPrice();
            this.outputPrice = first.outputPrice();
            this.cacheReadPrice = first.cacheReadPrice();
            this.cacheWritePrice = first.cacheWritePrice();
        } else {
            this.inputPrice = p.inputPrice();
            this.outputPrice = p.outputPrice();
            this.cacheReadPrice = p.cacheReadPrice();
            this.cacheWritePrice = p.cacheWritePrice();
        }
        this.pricingRules = rules;
    }

    public void replaceAliases(Collection<String> newAliases) {
        aliases.clear();
        aliases.addAll(newAliases);
    }

    public void replaceFallbackModels(Collection<String> newFallbacks) {
        this.fallbackModels = newFallbacks == null ? new ArrayList<>() : new ArrayList<>(newFallbacks);
    }

    public void replaceFallbackPolicy(FallbackPolicy newPolicy) {
        this.fallbackPolicy = newPolicy;
    }

    /** 基础 4 价或进阶 pricingRules 任意存在即视为已定价。 */
    public boolean isPriced() {
        return priced();
    }

    public boolean priced() {
        return inputPrice != null || (pricingRules != null && !pricingRules.hasNoRules());
    }

    /** 未定价时为 null。 */
    public ModelPrice toPrice() {
        if (!priced()) return null;
        PricingRules rules = pricingRules != null && !pricingRules.hasNoRules() ? pricingRules : null;
        if (inputPrice == null && rules != null && rules.hasLengthTiers()) {
            PricingRules.LengthTier first = rules.lengthTiers().getFirst();
            return new ModelPrice(name, first.inputPrice(), first.outputPrice(),
                    first.cacheReadPrice(), first.cacheWritePrice(), rules);
        }
        BigDecimal in = inputPrice == null ? BigDecimal.ZERO : inputPrice;
        BigDecimal out = outputPrice == null ? BigDecimal.ZERO : outputPrice;
        BigDecimal cr = cacheReadPrice == null ? BigDecimal.ZERO : cacheReadPrice;
        BigDecimal cw = cacheWritePrice == null ? BigDecimal.ZERO : cacheWritePrice;
        return new ModelPrice(name, in, out, cr, cw, rules);
    }
}
