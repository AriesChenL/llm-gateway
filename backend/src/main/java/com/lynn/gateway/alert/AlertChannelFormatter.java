package com.lynn.gateway.alert;

import tools.jackson.databind.json.JsonMapper;

/**
 * 告警渠道消息格式化扩展点（策略接口）：
 * 每种通知渠道（飞书、企业微信、Slack、Discord、自定义 Webhook 等）实现独立格式化器，
 * 后续新增渠道或自定义卡片样式只需注册新的 Spring Bean，无需改动派发主链路。
 */
public interface AlertChannelFormatter {

    AlertProvider provider();

    AlertWebhookFormatter.FormattedPayload format(AlertEvent event, String secret, JsonMapper json);
}
