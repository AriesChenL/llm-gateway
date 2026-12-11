package com.lynn.gateway.entity;

import com.lynn.gateway.domain.ModelPrice;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.Set;
import java.util.TreeSet;

/** 对外模型目录的一项：统一的对外模型名、价格（美元 / 百万 token，可以为空）和客户端别名。 */
@Entity
@Table(name = "models")
public class ModelEntity {
    @Id
    private String name;
    private BigDecimal inputPrice;
    private BigDecimal outputPrice;
    private BigDecimal cacheReadPrice;
    private BigDecimal cacheWritePrice;
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "model_aliases", joinColumns = @JoinColumn(name = "model"))
    @Column(name = "alias")
    private Set<String> aliases = new TreeSet<>();

    protected ModelEntity() {}

    public ModelEntity(String name) {
        this.name = name;
    }

    public String getName() { return name; }

    public Set<String> getAliases() { return Set.copyOf(aliases); }

    /** 四个价格要么都填，要么都为空（未定价）。 */
    public void price(ModelPrice p) {
        this.inputPrice = p == null ? null : p.inputPrice();
        this.outputPrice = p == null ? null : p.outputPrice();
        this.cacheReadPrice = p == null ? null : p.cacheReadPrice();
        this.cacheWritePrice = p == null ? null : p.cacheWritePrice();
    }

    public void replaceAliases(Collection<String> newAliases) {
        aliases.clear();
        aliases.addAll(newAliases);
    }

    public boolean priced() {
        return inputPrice != null;
    }

    /** 未定价时为 null。 */
    public ModelPrice toPrice() {
        return priced() ? new ModelPrice(name, inputPrice, outputPrice, cacheReadPrice, cacheWritePrice) : null;
    }
}
