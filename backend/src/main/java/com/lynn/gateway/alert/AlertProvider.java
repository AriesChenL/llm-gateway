package com.lynn.gateway.alert;

import com.lynn.gateway.common.GatewayException;
import java.util.Locale;

/** 告警 Webhook 渠道类型。 */
public enum AlertProvider {
    GENERIC("generic", "自定义 Webhook"),
    FEISHU("feishu", "飞书机器人"),
    WECOM("wecom", "企业微信"),
    SLACK("slack", "Slack"),
    DISCORD("discord", "Discord");

    private final String code;
    private final String label;

    AlertProvider(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() { return code; }
    public String label() { return label; }

    public static AlertProvider fromCode(String raw) {
        if (raw == null || raw.isBlank()) return GENERIC;
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        for (AlertProvider p : values()) {
            if (p.code.equals(norm)) return p;
        }
        throw GatewayException.badRequest("provider must be generic, feishu, wecom, slack or discord");
    }
}
