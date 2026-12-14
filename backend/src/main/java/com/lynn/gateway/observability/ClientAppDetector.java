package com.lynn.gateway.observability;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Locale;

/**
 * 从请求头（{@code X-Title} / {@code User-Agent} / {@code HTTP-Referer}）识别调用方客户端或 AI 编程工具，
 * 便于按工具维度（Claude Code / Codex / Cursor / OpenCode / SDK 等）统计费用与排查问题。
 */
public final class ClientAppDetector {
    private static final int MAX_NAME_LEN = 32;

    private ClientAppDetector() {}

    public static String detect(HttpServletRequest request) {
        if (request == null) return null;
        return detect(
                request.getHeader("User-Agent"),
                request.getHeader("X-Title"),
                request.getHeader("HTTP-Referer"));
    }

    public static String detect(String userAgent, String xTitle, String referer) {
        String combined = ((xTitle == null ? "" : xTitle) + " "
                + (userAgent == null ? "" : userAgent) + " "
                + (referer == null ? "" : referer)).toLowerCase(Locale.ROOT);

        if (combined.contains("claude-code") || combined.contains("claude-cli") || combined.contains("claude code")) {
            return "Claude Code";
        }
        if (combined.contains("codex")) {
            return "Codex";
        }
        if (combined.contains("cursor")) {
            return "Cursor";
        }
        if (combined.contains("opencode") || combined.contains("open-code")) {
            return "OpenCode";
        }
        if (combined.contains("roo-code") || combined.contains("roocode")) {
            return "Roo Code";
        }
        if (combined.contains("cline")) {
            return "Cline";
        }
        if (combined.contains("gemini-cli") || combined.contains("gemini cli")) {
            return "Gemini CLI";
        }
        if (combined.contains("windsurf")) {
            return "Windsurf";
        }
        if (combined.contains("aider")) {
            return "Aider";
        }
        if (combined.contains("continue")) {
            return "Continue";
        }
        if (combined.contains("open-webui") || combined.contains("openwebui")) {
            return "OpenWebUI";
        }
        if (combined.contains("cherry-studio") || combined.contains("cherrystudio")) {
            return "Cherry Studio";
        }
        if (combined.contains("chatbox")) {
            return "Chatbox";
        }
        if (combined.contains("lobechat") || combined.contains("lobe-chat")) {
            return "LobeChat";
        }
        if (combined.contains("dify")) {
            return "Dify";
        }
        if (xTitle != null && !xTitle.isBlank()) {
            return clean(xTitle);
        }
        if (userAgent == null || userAgent.isBlank()) return null;
        String ua = userAgent.toLowerCase(Locale.ROOT);
        if (ua.contains("openai/python") || ua.contains("openai-python") || ua.contains("anthropic-python")
                || ua.contains("python-httpx") || ua.contains("python-requests") || ua.contains("aiohttp")) {
            return "Python SDK";
        }
        if (ua.contains("openai/js") || ua.contains("openai-node") || ua.contains("anthropic-typescript")
                || ua.contains("anthropic/js") || ua.contains("node-fetch") || ua.contains("undici") || ua.contains("axios")) {
            return "Node SDK";
        }
        if (ua.contains("go-http-client") || ua.contains("openai-go")) {
            return "Go SDK";
        }
        if (ua.contains("java-http-client") || ua.contains("okhttp")) {
            return "Java SDK";
        }
        if (ua.startsWith("curl/")) {
            return "curl";
        }
        if (ua.contains("postman")) {
            return "Postman";
        }
        if (ua.contains("insomnia")) {
            return "Insomnia";
        }
        if (ua.startsWith("mozilla/")) {
            return "Browser";
        }
        int slash = userAgent.indexOf('/');
        int space = userAgent.indexOf(' ');
        int cut = slash > 0 ? slash : (space > 0 ? space : userAgent.length());
        String token = clean(userAgent.substring(0, cut));
        return token.isEmpty() ? null : token;
    }

    private static String clean(String raw) {
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_NAME_LEN) {
            return trimmed.substring(0, MAX_NAME_LEN);
        }
        return trimmed;
    }
}
