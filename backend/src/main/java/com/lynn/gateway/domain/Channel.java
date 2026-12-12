package com.lynn.gateway.domain;

import com.lynn.gateway.upstream.ProxyConfig;
import java.util.Map;
import org.jetbrains.annotations.NotNull;

/**
 * 可路由的上游渠道，{@code apiKey} 与 {@code proxyUrl} 已解密。只在转发链路内部使用。
 *
 * @param proxyUrl    渠道独立出站代理 URL（可空，{@code null} 表示直连）
 * @param deployments 对外模型 → 上游模型名
 */
public record Channel(long id, String name, String protocol, String baseUrl, String apiKey,
                      String proxyUrl, Map<String, String> deployments, int priority, int weight) {

    /** 兼容无代理构造签名（默认直连）。 */
    public Channel(long id, String name, String protocol, String baseUrl, String apiKey,
                   Map<String, String> deployments, int priority, int weight) {
        this(id, name, protocol, baseUrl, apiKey, null, deployments, priority, weight);
    }

    /** 对外模型在这个渠道上游叫什么；没配置时原样使用。 */
    public String upstreamModel(String model) {
        return deployments.getOrDefault(model, model);
    }

    @Override
    public @NotNull String toString() {
        return "Channel[id=" + id + ", name=" + name + ", protocol=" + protocol
                + ", baseUrl=" + baseUrl + ", apiKey=***, proxyUrl=" + ProxyConfig.mask(proxyUrl)
                + ", priority=" + priority + ", weight=" + weight + "]";
    }
}
