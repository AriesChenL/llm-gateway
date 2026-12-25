package com.lynn.gateway.protocol.ir;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * 网关内部统一请求模型（Canonical IR）。
 * 入口端（OpenAI / Anthropic）解码为此模型，再由目标渠道对应的原生协议适配器编码发往上游。
 */
public record CanonicalRequest(
        String model,
        boolean stream,
        List<CanonicalMessage> systemMessages,
        List<CanonicalMessage> messages,
        List<CanonicalTool> tools,
        CanonicalToolChoice toolChoice,
        Double temperature,
        Double topP,
        Integer maxTokens,
        List<String> stopSequences,
        Map<String, JsonNode> extraParams,
        Options options) {

    /**
     * 各家字段名不同、但含义相通的可选能力；null 表示调用方没有指定。
     *
     * @param reasoningEffort none / minimal / low / medium / high / xhigh / max
     */
    public record Options(ResponseFormat responseFormat, String reasoningEffort, Boolean parallelToolCalls) {
        public static final Options NONE = new Options(null, null, null);
    }

    /** 结构化输出；{@code schema} 为 null 表示只要求合法 JSON。 */
    public record ResponseFormat(String name, JsonNode schema, Boolean strict) {}

    public CanonicalRequest {
        systemMessages = systemMessages == null ? List.of() : List.copyOf(systemMessages);
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
        stopSequences = stopSequences == null ? List.of() : List.copyOf(stopSequences);
        extraParams = extraParams == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(extraParams));
        options = options == null ? Options.NONE : options;
    }

    public CanonicalRequest(String model, boolean stream, List<CanonicalMessage> systemMessages,
                            List<CanonicalMessage> messages, List<CanonicalTool> tools, CanonicalToolChoice toolChoice,
                            Double temperature, Double topP, Integer maxTokens, List<String> stopSequences,
                            Map<String, JsonNode> extraParams) {
        this(model, stream, systemMessages, messages, tools, toolChoice, temperature, topP, maxTokens,
                stopSequences, extraParams, Options.NONE);
    }

    public CanonicalRequest withModel(String upstreamModel) {
        return new CanonicalRequest(upstreamModel, stream, systemMessages, messages, tools, toolChoice,
                temperature, topP, maxTokens, stopSequences, extraParams, options);
    }

    /** 合并全部 system 指令文本；无 system 指令时返回空字符串。 */
    public String joinedSystemText() {
        StringBuilder sb = new StringBuilder();
        for (CanonicalMessage m : systemMessages) {
            String t = m.joinedText();
            if (!t.isEmpty()) {
                if (!sb.isEmpty()) sb.append("\n\n");
                sb.append(t);
            }
        }
        return sb.toString();
    }

    /** 建立 toolCallId → toolName 索引，供工具结果只带 id 不带 name 的协议（如 OpenAI/Anthropic → Gemini）反查工具名。 */
    public Map<String, String> toolCallNames() {
        Map<String, String> map = new LinkedHashMap<>();
        for (CanonicalMessage m : messages) {
            for (ContentPart part : m.parts()) {
                if (part instanceof ContentPart.ToolCallPart tc
                        && tc.id() != null && !tc.id().isEmpty()
                        && tc.name() != null && !tc.name().isEmpty()) {
                    map.put(tc.id(), tc.name());
                }
            }
        }
        return map;
    }
}
