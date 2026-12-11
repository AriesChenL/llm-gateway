package com.lynn.gateway.upstream;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 调用上游的超时配置（{@code gateway.upstream.*}）。默认值参照 LiteLLM（非流式 600 秒）
 * 和 new-api（流式两段数据间隔 120 秒）。
 *
 * @param connectTimeout           建立连接的超时
 * @param streamResponseTimeout    流式请求等响应头的超时；上游正常会立刻返回响应头
 * @param nonStreamResponseTimeout 非流式请求等响应头的超时；上游要生成完才返回，所以给得长
 * @param idleTimeout              读响应体时等下一段数据的最长时间
 */
@ConfigurationProperties("gateway.upstream")
public record UpstreamProperties(
        @DefaultValue("10s") Duration connectTimeout,
        @DefaultValue("60s") Duration streamResponseTimeout,
        @DefaultValue("600s") Duration nonStreamResponseTimeout,
        @DefaultValue("120s") Duration idleTimeout) {}
