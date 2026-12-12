package com.lynn.gateway.upstream.sdk;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.protocol.Protocol;
import jakarta.annotation.PreDestroy;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 厂商官方 SDK 执行器注册表：按 {@link Protocol} 路由到对应官方 Java SDK 客户端。
 */
@Component
public class VendorSdkRegistry {
    private final Map<Protocol, VendorSdkExecutor> executors;

    public VendorSdkRegistry(List<VendorSdkExecutor> executors) {
        Map<Protocol, VendorSdkExecutor> map = new EnumMap<>(Protocol.class);
        for (VendorSdkExecutor executor : executors) {
            if (map.put(executor.protocol(), executor) != null) {
                throw new IllegalStateException("duplicate SDK executor registered for protocol: " + executor.protocol());
            }
        }
        this.executors = Map.copyOf(map);
    }

    public Optional<VendorSdkExecutor> find(Protocol protocol) {
        return Optional.ofNullable(executors.get(protocol));
    }

    public VendorSdkExecutor require(Protocol protocol) {
        return find(protocol).orElseThrow(() ->
                GatewayException.badRequest("no official SDK executor configured for protocol " + protocol.id()));
    }

    @PreDestroy
    void shutdown() {
        executors.values().forEach(VendorSdkExecutor::close);
    }
}
