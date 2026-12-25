package com.lynn.gateway.domain;

import com.lynn.gateway.common.TextSanitizer;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 对某个渠道的一次尝试；status 为 0 表示连接失败，-1 表示熔断跳过。
 *
 * @param model 本次尝试所使用的对外模型名（未发生跨模型降级时可为 null，兼容历史 JSONB 数据）
 */
public record Attempt(
        long channelId,
        int status,
        String error,
        long ms,
        @JsonInclude(JsonInclude.Include.NON_NULL) String model) {

    public Attempt {
        error = TextSanitizer.stripNul(error);
    }

    public Attempt(long channelId, int status, String error, long ms) {
        this(channelId, status, error, ms, null);
    }
}
