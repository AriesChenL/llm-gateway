package com.lynn.gateway.catalog;

/** 后台修改了转发要用的数据，{@link RelayCatalog} 收到后在事务提交后清掉对应的缓存。 */
public record CatalogChangedEvent(Part part) {

    public enum Part {
        API_KEYS,
        CHANNELS,
        PRICES
    }
}
