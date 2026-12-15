package com.lynn.gateway.admin.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.util.List;

/**
 * 新建或整体更新渠道。新建时 {@code apiKey} 必填；更新时留空表示保留原来的 Key。
 * {@code proxyUrl} 可选，留空或 {@code null} 表示直连；支持 {@code http://}、{@code https://}、
 * {@code socks5://}、{@code socks5h://}（可带认证凭据）。
 * {@code priceMultiplier} 可选，留空默认 1；允许为 0（免费渠道）。
 *
 * @param deployments 这个渠道提供哪些对外模型，以及它们在上游叫什么
 */
public record ChannelRequest(
        @NotBlank String name,
        @NotBlank String protocol,
        @NotBlank @Pattern(regexp = "https?://[^/\\s]+.*", message = "must be an http(s) URL") String baseUrl,
        String apiKey,
        String proxyUrl,
        @NotEmpty List<@Valid Deployment> deployments,
        Integer priority,
        @Positive Integer weight,
        @PositiveOrZero BigDecimal priceMultiplier,
        Boolean enabled) {

    /** 兼容省略 priceMultiplier 的构造签名（默认 1）。 */
    public ChannelRequest(String name, String protocol, String baseUrl, String apiKey, String proxyUrl,
                          List<Deployment> deployments, Integer priority, Integer weight, Boolean enabled) {
        this(name, protocol, baseUrl, apiKey, proxyUrl, deployments, priority, weight, null, enabled);
    }

    /**
     * @param model         目录里的对外模型名
     * @param upstreamModel 它在这个渠道上游的名字，留空表示和对外名一样
     */
    public record Deployment(@NotBlank String model, String upstreamModel) {}
}
