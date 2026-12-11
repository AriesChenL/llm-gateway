package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.util.List;
import java.util.Map;

/** 新建或整体更新渠道。新建时 {@code apiKey} 必填；更新时留空表示保留原来的 Key。 */
public record ChannelRequest(
        @NotBlank String name,
        @NotBlank String protocol,
        @NotBlank @Pattern(regexp = "https?://[^/\\s]+.*", message = "must be an http(s) URL") String baseUrl,
        String apiKey,
        @NotEmpty List<@NotBlank String> models,
        Map<String, String> modelMap,
        Integer priority,
        @Positive Integer weight,
        Boolean enabled) {}
