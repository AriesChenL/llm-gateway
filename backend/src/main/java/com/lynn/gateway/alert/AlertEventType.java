package com.lynn.gateway.alert;

import com.lynn.gateway.common.GatewayException;
import java.util.Locale;

/** 网关支持的告警通知事件类型。 */
public enum AlertEventType {
    CHANNEL_TRIPPED("channel_tripped", "渠道触发熔断", "danger"),
    CHANNEL_RECOVERED("channel_recovered", "渠道恢复健康", "ok"),
    CHANNEL_DEGRADED("channel_degraded", "渠道响应偏慢降权", "warn"),
    KEY_BUDGET_WARNING("key_budget_warning", "Key 周期预算预警（80%）", "warn"),
    KEY_BUDGET_EXCEEDED("key_budget_exceeded", "Key 周期预算用尽", "danger"),
    USER_LOW_BALANCE("user_low_balance", "用户余额偏低", "warn");

    private final String code;
    private final String label;
    private final String level;

    AlertEventType(String code, String label, String level) {
        this.code = code;
        this.label = label;
        this.level = level;
    }

    public String code() { return code; }
    public String label() { return label; }
    public String level() { return level; }

    public static AlertEventType fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw GatewayException.badRequest("alert event type must not be blank");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        for (AlertEventType t : values()) {
            if (t.code.equals(norm)) return t;
        }
        throw GatewayException.badRequest("unknown alert event type: " + raw);
    }
}
