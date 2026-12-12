package com.lynn.gateway.protocol.ir;

/** 内部统一工具选择策略。 */
public record CanonicalToolChoice(Mode mode, String toolName) {

    public enum Mode {
        AUTO,
        NONE,
        REQUIRED,
        SPECIFIC
    }

    public static CanonicalToolChoice auto() {
        return new CanonicalToolChoice(Mode.AUTO, null);
    }

    public static CanonicalToolChoice none() {
        return new CanonicalToolChoice(Mode.NONE, null);
    }

    public static CanonicalToolChoice required() {
        return new CanonicalToolChoice(Mode.REQUIRED, null);
    }

    public static CanonicalToolChoice specific(String toolName) {
        return new CanonicalToolChoice(Mode.SPECIFIC, toolName);
    }
}
