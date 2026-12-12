package com.lynn.gateway.admin.dto;

/**
 * 拉取上游模型列表。
 * 新建渠道时传入 {@code protocol}、{@code baseUrl}、{@code apiKey} 与可选 {@code proxyUrl}；
 * 编辑已有渠道时 {@code apiKey} 可留空、{@code proxyUrl} 可回传脱敏值或留空（未传时用 {@code channelId} 已保存配置）。
 */
public record UpstreamModelsRequest(String protocol, String baseUrl, String apiKey, String proxyUrl, Long channelId) {}
