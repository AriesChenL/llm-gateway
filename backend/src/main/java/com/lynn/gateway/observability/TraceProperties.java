package com.lynn.gateway.observability;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Trace 前缀诊断与上游请求快照配置（{@code gateway.trace.*}）。
 *
 * @param storeRequestPreview 是否保存脱敏截断后的发往上游请求 JSON 快照（关闭后仍保留哈希与消息条数）
 * @param maxPreviewChars     单条请求快照的最大字符数，超出部分自动截断
 */
@ConfigurationProperties("gateway.trace")
public record TraceProperties(
        @DefaultValue("true") boolean storeRequestPreview,
        @DefaultValue("16384") int maxPreviewChars) {

    public TraceProperties {
        maxPreviewChars = Math.clamp(maxPreviewChars, 512, 262_144);
    }

    public static TraceProperties defaults() {
        return new TraceProperties(true, 16_384);
    }
}
