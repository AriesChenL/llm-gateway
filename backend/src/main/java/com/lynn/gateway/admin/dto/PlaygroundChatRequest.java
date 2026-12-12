package com.lynn.gateway.admin.dto;

import com.lynn.gateway.protocol.Protocol;
import java.util.List;

/**
 * 管理端 Playground（模型调试台）对话调试请求体。
 *
 * @param model               模型目录中的对外模型名（支持别名解析）
 * @param ingressProtocol     模拟网关入口协议：{@code openai} | {@code openai_responses} | {@code anthropic}（默认 {@code openai}）
 * @param channelId           可选：为空按网关真实路由与容灾自动选渠道；非空则定向直测该渠道
 * @param stream              是否流式返回 SSE（默认 {@code true}）
 * @param systemPrompt        可选系统提示词
 * @param messages            多轮对话历史（{@code role} 仅限 {@code user} / {@code assistant}）
 * @param temperature         可选采样温度
 * @param maxTokens           可选最大输出 token 数
 * @param enablePromptCaching 可选：当 {@code ingressProtocol} 为 {@code anthropic} 且为 {@code true} 时，
 *                            自动在 System Prompt 与历史末尾消息注入 {@code cache_control: { type: "ephemeral" }} 断点
 */
public record PlaygroundChatRequest(
        String model,
        String ingressProtocol,
        Long channelId,
        Boolean stream,
        String systemPrompt,
        List<Message> messages,
        Double temperature,
        Integer maxTokens,
        Boolean enablePromptCaching) {

    public record Message(String role, String content) {}

    public String resolvedIngressProtocol() {
        if (ingressProtocol == null || ingressProtocol.isBlank()) return Protocol.OPENAI.id();
        return Protocol.normalize(ingressProtocol);
    }

    public boolean resolvedStream() {
        return stream == null || stream;
    }

    public boolean promptCachingEnabled() {
        return Boolean.TRUE.equals(enablePromptCaching);
    }
}
