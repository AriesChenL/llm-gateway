package com.lynn.gateway.protocol.ir;

import java.util.List;

/** 内部统一对话消息。 */
public record CanonicalMessage(Role role, List<ContentPart> parts) {

    public enum Role {
        SYSTEM,
        USER,
        ASSISTANT,
        TOOL
    }

    public CanonicalMessage {
        parts = parts == null ? List.of() : List.copyOf(parts);
    }

    public String joinedText() {
        StringBuilder sb = new StringBuilder();
        for (ContentPart part : parts) {
            if (part instanceof ContentPart.TextPart(String text) && !text.isEmpty()) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(text);
            }
        }
        return sb.toString();
    }
}
