package com.lynn.gateway.domain;

import java.math.BigDecimal;
import java.util.Map;

/**
 * 给管理员看的渠道信息：不含上游 Key；{@code proxyUrl} 如有认证密码已自动脱敏。
 *
 * @param proxyUrl        渠道转发代理（直连为 {@code null}；带密码时密码替换为 {@code ****}）
 * @param deployments     这个渠道提供的对外模型 → 它在上游的名字
 * @param priceMultiplier 渠道级统一计费倍率（默认 1）
 */
public record ChannelSummary(long id, String name, String protocol, String baseUrl, String proxyUrl,
                             Map<String, String> deployments, int priority, int weight,
                             BigDecimal priceMultiplier, boolean enabled) {}
