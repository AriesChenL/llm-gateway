package com.lynn.gateway.protocol.ir;

import java.util.List;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;

/**
 * 内部统一内容块（Canonical IR）：覆盖普通文本、深度思考/推理内容、图片与文件、工具调用与工具结果。
 */
public sealed interface ContentPart {

    record TextPart(String text) implements ContentPart {
        public TextPart {
            text = text == null ? "" : text;
        }
    }

    /** 思考/推理过程文本（OpenAI/DeepSeek/GLM reasoning_content、Anthropic thinking、Gemini thought）。 */
    record ReasoningPart(String text) implements ContentPart {
        public ReasoningPart {
            text = text == null ? "" : text;
        }
    }

    /** 多模态图片：支持 base64 内联数据（mimeType + base64Data）或远程 URL。 */
    record ImagePart(String mimeType, String base64Data, String url) implements ContentPart {
        /** 优先返回远程 URL；否则将内联 base64 数据拼装为 RFC 2397 data URI。 */
        public String resolveUrl() {
            if (url != null && !url.isEmpty()) return url;
            if (base64Data != null && !base64Data.isEmpty()) {
                String mime = mimeType != null && !mimeType.isEmpty() ? mimeType : "image/png";
                return "data:" + mime + ";base64," + base64Data;
            }
            return null;
        }
    }

    /** 文件（如 PDF）：base64 内联数据或远程 URL。 */
    record FilePart(String mimeType, String base64Data, String url, String filename) implements ContentPart {
        public String dataUri() {
            return "data:" + mimeType + ";base64," + base64Data;
        }
    }

    /** 模型发起的工具调用。 */
    record ToolCallPart(String id, String name, JsonNode arguments) implements ContentPart {}

    /** 调用方回传的工具执行结果，可同时包含文本、图片与文件。 */
    record ToolResultPart(String toolCallId, String name, List<ContentPart> content, boolean isError) implements ContentPart {
        public ToolResultPart {
            content = content == null ? List.of() : List.copyOf(content);
        }

        public ToolResultPart(String toolCallId, String name, String text, boolean isError) {
            this(toolCallId, name, text == null || text.isEmpty() ? List.of() : List.of(new TextPart(text)), isError);
        }

        public String text() {
            return content.stream().filter(TextPart.class::isInstance).map(p -> ((TextPart) p).text())
                    .collect(Collectors.joining("\n"));
        }

        /** 文本以外的内容；多数协议的工具结果只能放文本，要另找位置放。 */
        public List<ContentPart> media() {
            return content.stream().filter(p -> !(p instanceof TextPart)).toList();
        }
    }
}
