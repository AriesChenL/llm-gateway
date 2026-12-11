package com.lynn.gateway.domain;

import java.util.Map;

/**
 * 给管理员看的渠道信息：不含上游 Key。
 *
 * @param deployments 这个渠道提供的对外模型 → 它在上游的名字
 */
public record ChannelSummary(long id, String name, String protocol, String baseUrl, Map<String, String> deployments,
                             int priority, int weight, boolean enabled) {}
