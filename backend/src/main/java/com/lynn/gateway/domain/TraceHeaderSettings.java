package com.lynn.gateway.domain;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * 自定义请求头与 Session 归类策略：
 * <ul>
 *   <li>{@code sessionHeaders}：按优先级有序提取 Session ID 的 HTTP Header 名列表（默认 {@code X-Session-Id}、{@code X-Conversation-Id}）</li>
 *   <li>{@code tagPrefix}：自动收集扩展标签的 Header 前缀（如 {@code X-Tag-}，匹配 {@code X-Tag-Agent: planner} → {@code agent=planner}）；留空表示关闭前缀采集</li>
 *   <li>{@code extraHeaders}：额外按精确 Header 名采集进 {@code customHeaders} 的自定义白名单（如 {@code X-Agent-Step}）</li>
 *   <li>{@code sessionAffinityEnabled}：请求携带 Session ID 时，是否优先按 Session ID 做渠道会话亲和路由（提升 ReAct Agent 多轮 Prompt Cache 命中率）</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TraceHeaderSettings(
        List<String> sessionHeaders,
        String tagPrefix,
        List<String> extraHeaders,
        boolean sessionAffinityEnabled) {

    /** 后两个分别由 Claude Code 与 Codex 自动携带。 */
    public static final List<String> DEFAULT_SESSION_HEADERS = List.of(
            "X-Session-Id", "X-Conversation-Id", "X-Claude-Code-Session-Id", "Session-Id");
    public static final String DEFAULT_TAG_PREFIX = "X-Tag-";
    public static final int MAX_SESSION_HEADERS = 10;
    public static final int MAX_EXTRA_HEADERS = 20;

    public static TraceHeaderSettings defaults() {
        return new TraceHeaderSettings(DEFAULT_SESSION_HEADERS, DEFAULT_TAG_PREFIX, List.of(), true);
    }

    public List<String> resolvedSessionHeaders() {
        return sessionHeaders == null ? List.of() : sessionHeaders;
    }

    public String resolvedTagPrefix() {
        return tagPrefix == null ? "" : tagPrefix;
    }

    public List<String> resolvedExtraHeaders() {
        return extraHeaders == null ? List.of() : extraHeaders;
    }
}
