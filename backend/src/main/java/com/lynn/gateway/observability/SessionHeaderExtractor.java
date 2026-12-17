package com.lynn.gateway.observability;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.TraceHeaderSettings;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 从调用方 HTTP 请求头中安全提取 Session ID 与自定义扩展标签（用于 ReAct Agent 多轮会话归类与回溯），
 * 同时校验后台自定义 Header 提取配置，严格屏蔽鉴权与 Cookie 等敏感头。
 */
public final class SessionHeaderExtractor {
    public static final int MAX_SESSION_ID_LEN = 128;
    public static final int MAX_CUSTOM_HEADER_COUNT = 20;
    public static final int MAX_CUSTOM_VALUE_LEN = 256;
    private static final Pattern HEADER_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$");
    private static final Pattern PREFIX_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,31}$");

    /** 敏感或传输层请求头黑名单（全部小写），绝不采集入库。 */
    static final Set<String> BLOCKED_HEADERS = Set.of(
            "authorization",
            "proxy-authorization",
            "x-api-key",
            "api-key",
            "cookie",
            "set-cookie",
            "host",
            "content-length",
            "content-type",
            "connection",
            "accept-encoding",
            "transfer-encoding");

    private SessionHeaderExtractor() {}

    public record Extracted(String sessionId, Map<String, String> customHeaders) {
        public static final Extracted EMPTY = new Extracted(null, Map.of());
    }

    /** 按生效配置从请求头提取 Session ID 与自定义标签。 */
    public static Extracted extract(HttpServletRequest request, TraceHeaderSettings settings) {
        if (request == null) return Extracted.EMPTY;
        TraceHeaderSettings cfg = settings == null ? TraceHeaderSettings.defaults() : settings;

        String sessionId = null;
        for (String headerName : cfg.resolvedSessionHeaders()) {
            if (headerName == null || headerName.isBlank()) continue;
            String raw = request.getHeader(headerName);
            String cleaned = sanitize(raw, MAX_SESSION_ID_LEN);
            if (cleaned != null) {
                sessionId = cleaned;
                break;
            }
        }

        Map<String, String> tags = new LinkedHashMap<>();
        String prefix = cfg.resolvedTagPrefix().trim();
        if (!prefix.isEmpty()) {
            String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
            Enumeration<String> names = request.getHeaderNames();
            if (names != null) {
                while (names.hasMoreElements() && tags.size() < MAX_CUSTOM_HEADER_COUNT) {
                    String name = names.nextElement();
                    if (name == null) continue;
                    String lowerName = name.toLowerCase(Locale.ROOT);
                    if (BLOCKED_HEADERS.contains(lowerName)) continue;
                    if (lowerName.startsWith(lowerPrefix) && lowerName.length() > lowerPrefix.length()) {
                        String key = lowerName.substring(lowerPrefix.length());
                        String val = sanitize(request.getHeader(name), MAX_CUSTOM_VALUE_LEN);
                        if (val != null) {
                            tags.putIfAbsent(key, val);
                        }
                    }
                }
            }
        }

        for (String extra : cfg.resolvedExtraHeaders()) {
            if (tags.size() >= MAX_CUSTOM_HEADER_COUNT) break;
            if (extra == null || extra.isBlank()) continue;
            String lower = extra.trim().toLowerCase(Locale.ROOT);
            if (BLOCKED_HEADERS.contains(lower)) continue;
            String val = sanitize(request.getHeader(extra.trim()), MAX_CUSTOM_VALUE_LEN);
            if (val != null) {
                tags.putIfAbsent(lower, val);
            }
        }

        return new Extracted(sessionId, tags.isEmpty() ? Map.of() : Map.copyOf(tags));
    }

    /** 校验并规范化后台提交的自定义 Header 配置。 */
    public static TraceHeaderSettings validateAndNormalize(TraceHeaderSettings raw) {
        if (raw == null) return TraceHeaderSettings.defaults();

        List<String> sessionHeaders = normalizeHeaderList(
                raw.sessionHeaders(), TraceHeaderSettings.MAX_SESSION_HEADERS, "Session Header");
        List<String> extraHeaders = normalizeHeaderList(
                raw.extraHeaders(), TraceHeaderSettings.MAX_EXTRA_HEADERS, "自定义扩展 Header");

        String prefix = raw.tagPrefix() == null ? "" : raw.tagPrefix().trim();
        if (!prefix.isEmpty() && !PREFIX_PATTERN.matcher(prefix).matches()) {
            throw GatewayException.badRequest("扩展标签前缀格式无效（仅支持字母、数字、连字符和下划线，如 X-Tag-）");
        }
        if (!prefix.isEmpty() && BLOCKED_HEADERS.contains(prefix.toLowerCase(Locale.ROOT))) {
            throw GatewayException.badRequest("扩展标签前缀不能使用敏感头名：" + prefix);
        }

        return new TraceHeaderSettings(sessionHeaders, prefix, extraHeaders, raw.sessionAffinityEnabled());
    }

    private static List<String> normalizeHeaderList(List<String> rawList, int maxCount, String label) {
        if (rawList == null || rawList.isEmpty()) return List.of();
        Map<String, String> dedup = new LinkedHashMap<>();
        for (String item : rawList) {
            if (item == null || item.isBlank()) continue;
            String trimmed = item.trim();
            if (!HEADER_NAME_PATTERN.matcher(trimmed).matches()) {
                throw GatewayException.badRequest(label + " 名称无效：" + trimmed);
            }
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (BLOCKED_HEADERS.contains(lower)) {
                throw GatewayException.badRequest(label + " 不允许采集敏感请求头：" + trimmed);
            }
            dedup.putIfAbsent(lower, trimmed);
        }
        if (dedup.size() > maxCount) {
            throw GatewayException.badRequest(label + " 最多支持配置 " + maxCount + " 个");
        }
        return List.copyOf(new LinkedHashSet<>(dedup.values()));
    }

    private static String sanitize(String raw, int maxLen) {
        if (raw == null) return null;
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F) continue;
            sb.append(c);
            if (sb.length() >= maxLen) break;
        }
        String trimmed = sb.toString().trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
