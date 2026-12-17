package com.lynn.gateway.cluster;

import com.lynn.gateway.catalog.CatalogChangedEvent;
import java.util.Optional;

/** 跨实例广播的集群失效事件，通过 Redis Pub/Sub 同步到其他副本。 */
public enum ClusterEvent {
    CATALOG_API_KEYS,
    CATALOG_CHANNELS,
    CATALOG_MODELS,
    BREAKER_SETTINGS,
    ALERT_WEBHOOKS,
    USERS,
    TRACE_HEADERS,
    ADMIN_TOKENS;

    public static ClusterEvent forCatalog(CatalogChangedEvent.Part part) {
        return switch (part) {
            case API_KEYS -> CATALOG_API_KEYS;
            case CHANNELS -> CATALOG_CHANNELS;
            case MODELS -> CATALOG_MODELS;
        };
    }

    public Optional<CatalogChangedEvent.Part> catalogPart() {
        return switch (this) {
            case CATALOG_API_KEYS -> Optional.of(CatalogChangedEvent.Part.API_KEYS);
            case CATALOG_CHANNELS -> Optional.of(CatalogChangedEvent.Part.CHANNELS);
            case CATALOG_MODELS -> Optional.of(CatalogChangedEvent.Part.MODELS);
            case BREAKER_SETTINGS, ALERT_WEBHOOKS, USERS, TRACE_HEADERS, ADMIN_TOKENS -> Optional.empty();
        };
    }
}
