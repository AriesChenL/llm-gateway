package com.lynn.gateway.entity;

import com.lynn.gateway.domain.ModelPrice;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;

/** 价格单位为美元 / 百万 token，按对外模型名区分。 */
@Entity
@Table(name = "models")
public class ModelPriceEntity {
    @Id
    private String name;
    private BigDecimal inputPrice;
    private BigDecimal outputPrice;
    private BigDecimal cacheReadPrice;
    private BigDecimal cacheWritePrice;

    protected ModelPriceEntity() {}

    public static ModelPriceEntity of(ModelPrice p) {
        ModelPriceEntity e = new ModelPriceEntity();
        e.name = p.name();
        e.inputPrice = p.inputPrice();
        e.outputPrice = p.outputPrice();
        e.cacheReadPrice = p.cacheReadPrice();
        e.cacheWritePrice = p.cacheWritePrice();
        return e;
    }

    public ModelPrice toPrice() {
        return new ModelPrice(name, inputPrice, outputPrice, cacheReadPrice, cacheWritePrice);
    }
}
