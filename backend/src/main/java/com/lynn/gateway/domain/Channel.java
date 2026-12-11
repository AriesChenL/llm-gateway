package com.lynn.gateway.domain;

import java.util.Map;

/**
 * 可路由的上游渠道，{@code apiKey} 已解密。只在转发链路内部使用。
 *
 * @param deployments 对外模型 → 上游模型名
 */
public record Channel(long id, String name, String protocol, String baseUrl, String apiKey,
                      Map<String, String> deployments, int priority, int weight) {

    /** 对外模型在这个渠道上游叫什么；没配置时原样使用。 */
    public String upstreamModel(String model) {
        return deployments.getOrDefault(model, model);
    }
}
