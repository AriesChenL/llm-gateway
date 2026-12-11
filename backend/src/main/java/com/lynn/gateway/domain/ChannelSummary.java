package com.lynn.gateway.domain;

import java.util.List;
import java.util.Map;

/** 给管理员看的渠道信息：不含上游 Key。 */
public record ChannelSummary(long id, String name, String protocol, String baseUrl, List<String> models,
                             Map<String, String> modelMap, int priority, int weight, boolean enabled) {}
