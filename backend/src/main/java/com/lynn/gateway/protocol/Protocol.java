package com.lynn.gateway.protocol;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * 网关一等公民协议标识，对应 {@code channels.protocol} 列的规范小写取值。
 */
public enum Protocol {
    OPENAI("openai"),
    OPENAI_RESPONSES("openai_responses"),
    ANTHROPIC("anthropic"),
    GEMINI("gemini"),
    DEEPSEEK("deepseek"),
    GLM("glm");

    private final String id;

    Protocol(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static Optional<Protocol> fromId(String value) {
        if (value == null || value.isBlank()) return Optional.empty();
        String normalized = normalize(value);
        return Arrays.stream(values()).filter(p -> p.id.equals(normalized)).findFirst();
    }

    public static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
