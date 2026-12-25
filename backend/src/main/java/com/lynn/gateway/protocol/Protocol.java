package com.lynn.gateway.protocol;

import java.util.Locale;

/**
 * 网关一等公民协议标识，对应 {@code channels.protocol} 列的规范小写取值。
 */
public enum Protocol {
    OPENAI("openai"),
    OPENAI_RESPONSES("openai_responses"),
    ANTHROPIC("anthropic"),
    GEMINI("gemini"),
    DEEPSEEK("deepseek"),
    GLM("glm"),
    KIMI("kimi"),
    QWEN("qwen"),
    OPENROUTER("openrouter"),
    TYPESAFE("typesafe");

    private final String id;

    Protocol(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
