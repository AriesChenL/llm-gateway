package com.lynn.gateway.catalog;

/** 后台修改了转发要用的数据，{@link RelayCatalog} 收到后在事务提交后清掉对应的缓存。 */
public record CatalogChangedEvent(Part part) {

    public enum Part {
        API_KEYS,
        CHANNELS,
        /** 模型目录：价格、别名、新增或删除模型。 */
        MODELS
    }
}
