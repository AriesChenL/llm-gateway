package com.lynn.gateway.protocol.endpoint;

import com.lynn.gateway.protocol.Protocol;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** 非对话接口的适配器注册表：按操作类型与上游渠道 {@link Protocol} 查找 {@link EndpointAdapter}。 */
@Component
public class EndpointRegistry {
    private record Key(RelayOperation operation, Protocol protocol) {}

    private final Map<Key, EndpointAdapter> adapters;

    public EndpointRegistry(List<EndpointAdapter> list) {
        Map<Key, EndpointAdapter> map = new HashMap<>();
        for (EndpointAdapter adapter : list) {
            for (Protocol protocol : adapter.supportedProtocols()) {
                if (map.put(new Key(adapter.operation(), protocol), adapter) != null) {
                    throw new IllegalStateException("duplicate " + adapter.operation() + " adapter registered for " + protocol);
                }
            }
        }
        this.adapters = Map.copyOf(map);
    }

    public Optional<EndpointAdapter> find(RelayOperation operation, Protocol protocol) {
        return Optional.ofNullable(adapters.get(new Key(operation, protocol)));
    }
}
