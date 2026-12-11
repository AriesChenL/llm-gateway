package com.lynn.gateway.domain;

import java.util.Map;

/** 可路由的上游渠道，{@code apiKey} 已解密。只在转发链路内部使用。 */
public record Channel(long id, String name, String protocol, String baseUrl, String apiKey,
                      Map<String, String> modelMap, int priority, int weight) {

    public String upstreamModel(String clientModel) {
        return modelMap.getOrDefault(clientModel, clientModel);
    }
}
