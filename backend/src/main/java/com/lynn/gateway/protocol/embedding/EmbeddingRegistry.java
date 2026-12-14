package com.lynn.gateway.protocol.embedding;

import com.lynn.gateway.protocol.Protocol;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 向量协议适配器注册表：按上游渠道 {@link Protocol} 查找对应的 {@link EmbeddingAdapter}。
 */
@Component
public class EmbeddingRegistry {
    private final Map<Protocol, EmbeddingAdapter> adapters;

    public EmbeddingRegistry(List<EmbeddingAdapter> list) {
        EnumMap<Protocol, EmbeddingAdapter> map = new EnumMap<>(Protocol.class);
        if (list != null) {
            for (EmbeddingAdapter adapter : list) {
                for (Protocol protocol : adapter.supportedProtocols()) {
                    if (map.put(protocol, adapter) != null) {
                        throw new IllegalStateException("duplicate embedding adapter registered for " + protocol);
                    }
                }
            }
        }
        this.adapters = Map.copyOf(map);
    }

    public Optional<EmbeddingAdapter> find(Protocol protocol) {
        return protocol == null ? Optional.empty() : Optional.ofNullable(adapters.get(protocol));
    }
}
