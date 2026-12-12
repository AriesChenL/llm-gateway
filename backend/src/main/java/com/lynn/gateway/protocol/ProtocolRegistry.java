package com.lynn.gateway.protocol;

import com.lynn.gateway.common.GatewayException;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/**
 * 协议适配器注册表：统一管理所有已注册的一等公民协议适配器，提供大小写不敏感查找与校验。
 */
@Component
public class ProtocolRegistry {
    private final Map<String, ProtocolAdapter> adapters;
    private final Set<String> supportedIds;
    private final Set<String> ingressIds;

    public ProtocolRegistry(List<ProtocolAdapter> adapters) {
        Map<String, ProtocolAdapter> map = new LinkedHashMap<>();
        TreeSet<String> ids = new TreeSet<>();
        TreeSet<String> ingress = new TreeSet<>();
        for (ProtocolAdapter adapter : adapters) {
            String id = Protocol.normalize(adapter.id());
            if (map.put(id, adapter) != null) {
                throw new IllegalStateException("duplicate protocol adapter registered for id: " + id);
            }
            ids.add(id);
            if (adapter.supportsIngress()) {
                ingress.add(id);
            }
        }
        this.adapters = Collections.unmodifiableMap(map);
        this.supportedIds = Collections.unmodifiableSet(ids);
        this.ingressIds = Collections.unmodifiableSet(ingress);
    }

    public Optional<ProtocolAdapter> find(String protocolId) {
        if (protocolId == null || protocolId.isBlank()) return Optional.empty();
        return Optional.ofNullable(adapters.get(Protocol.normalize(protocolId)));
    }

    public ProtocolAdapter require(String protocolId) {
        return find(protocolId).orElseThrow(() ->
                GatewayException.badRequest("protocol must be one of " + supportedIds));
    }

    public Optional<ProtocolAdapter> findIngress(String protocolId) {
        return find(protocolId).filter(ProtocolAdapter::supportsIngress);
    }

    public ProtocolAdapter requireIngress(String protocolId) {
        return findIngress(protocolId).orElseThrow(() ->
                GatewayException.badRequest("ingress protocol must be one of " + ingressIds));
    }

    public Set<String> supportedIds() {
        return supportedIds;
    }

    public Set<String> ingressIds() {
        return ingressIds;
    }

    public Collection<ProtocolAdapter> all() {
        return adapters.values();
    }
}
