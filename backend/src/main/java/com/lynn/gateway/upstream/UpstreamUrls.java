package com.lynn.gateway.upstream;

import java.net.URI;
import java.util.regex.Pattern;

/**
 * 上游 Base URL 与协议路径归一化工具（单一事实来源），
 * 避免重复拼接 {@code /v1}、{@code /v1beta} 等版本段导致 404。
 */
public final class UpstreamUrls {
    /** baseUrl 末尾已包含版本段（如 /v1、/v3、/v4）或 OpenAI 兼容命名空间（如 /v1beta/openai）时不再重复拼接 /v1。 */
    private static final Pattern VERSIONED_OR_COMPAT_SUFFIX =
            Pattern.compile("/(v\\d+[a-z0-9-]*|openai)$", Pattern.CASE_INSENSITIVE);

    /** Gemini baseUrl 误贴 /v1beta 或 /v1 后缀时避免与 /v1beta/models/... 重复拼接。 */
    private static final Pattern GEMINI_VERSION_SUFFIX =
            Pattern.compile("/(v1beta|v1)$", Pattern.CASE_INSENSITIVE);

    private UpstreamUrls() {}

    /** 去除首尾空白及末尾多余斜杠。 */
    public static String stripTrailingSlashes(String baseUrl) {
        return baseUrl.trim().replaceAll("/+$", "");
    }

    /**
     * 拼接渠道基础地址与协议路径。常规上游（如 {@code https://api.openai.com}）直接追加完整路径；
     * 若 {@code baseUrl} 末尾已带版本段或 OpenAI 兼容前缀（如 Gemini {@code /v1beta/openai}、GLM {@code /api/paas/v4}
     * 或误贴的 {@code /v1}、{@code /v1beta}），则去掉协议路径重复的版本前缀，避免重复拼接或 404。
     */
    public static URI resolveUri(String baseUrl, String path) {
        String normalizedBase = stripTrailingSlashes(baseUrl);
        String normalizedPath = path.startsWith("/") ? path : "/" + path;
        String basePath = URI.create(normalizedBase).getPath();
        if (normalizedPath.startsWith("/v1/")
                && basePath != null && VERSIONED_OR_COMPAT_SUFFIX.matcher(basePath).find()) {
            normalizedPath = normalizedPath.substring(3);
        } else if (normalizedPath.startsWith("/v1beta/")
                && basePath != null && GEMINI_VERSION_SUFFIX.matcher(basePath).find()) {
            normalizedPath = normalizedPath.substring(7);
        }
        return URI.create(normalizedBase + normalizedPath);
    }

}
