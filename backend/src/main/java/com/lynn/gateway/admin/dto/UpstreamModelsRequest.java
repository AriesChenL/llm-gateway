package com.lynn.gateway.admin.dto;

/**
 * 拉取上游模型列表。新建渠道时三项都要填；编辑已有渠道时 {@code apiKey} 可以留空，用 {@code channelId} 里存的 Key。
 */
public record UpstreamModelsRequest(String protocol, String baseUrl, String apiKey, Long channelId) {}
