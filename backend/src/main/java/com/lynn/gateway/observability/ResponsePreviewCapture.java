package com.lynn.gateway.observability;

import com.lynn.gateway.billing.TokenEstimator;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 统一提取并截断上游助手响应预览（文本正文、思考推理过程与 Tool Call 列表），
 * 供 ReAct Agent 会话逐步回溯与单条 Trace 详情展示；严格受 {@link TraceProperties#maxPreviewChars()} 内存与存储上限约束。
 */
public final class ResponsePreviewCapture {
    private static final int MAX_TOOL_CALLS = 16;

    private ResponsePreviewCapture() {}

    /** 从统一 IR 非流式响应构建精炼 JSON 预览。 */
    public static String fromCanonical(CanonicalResponse response, TraceProperties properties, JsonMapper json) {
        TraceProperties props = properties == null ? TraceProperties.defaults() : properties;
        if (!props.storeRequestPreview() || response == null) return null;

        int budget = props.maxPreviewChars();
        StringBuilder text = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        ArrayNode toolCalls = JsonNodeFactory.instance.arrayNode();

        for (ContentPart part : response.content()) {
            switch (part) {
                case ContentPart.TextPart tp -> appendBounded(text, tp.text(), budget);
                case ContentPart.ReasoningPart rp -> appendBounded(reasoning, rp.text(), budget / 2);
                case ContentPart.ToolCallPart tc -> {
                    if (toolCalls.size() < MAX_TOOL_CALLS) {
                        ObjectNode tcNode = toolCalls.addObject();
                        if (tc.id() != null && !tc.id().isEmpty()) tcNode.put("id", tc.id());
                        if (tc.name() != null && !tc.name().isEmpty()) tcNode.put("name", tc.name());
                        if (tc.arguments() != null && !tc.arguments().isNull()) {
                            tcNode.put("arguments", truncate(tc.arguments().toString(), Math.min(2048, budget / 4)));
                        }
                    }
                }
                default -> {}
            }
        }
        String stop = response.stopReason() == null ? null : response.stopReason().name().toLowerCase();
        return serializePreview(text.toString(), reasoning.toString(), toolCalls, stop, budget, json);
    }

    /** 从同协议直通的非流式原始 JSON 响应构建预览（优先解码为统一格式，解析失败回退截断文本）。 */
    public static String fromRawJson(byte[] body, ProtocolAdapter adapter, String externalModel,
                                     TraceProperties properties, JsonMapper json) {
        TraceProperties props = properties == null ? TraceProperties.defaults() : properties;
        if (!props.storeRequestPreview() || body == null || body.length == 0) return null;
        String raw = new String(body, StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) return null;
        try {
            JsonNode root = json.readTree(raw);
            CanonicalResponse decoded = adapter.decodeResponse(root, externalModel);
            String structured = fromCanonical(decoded, props, json);
            if (structured != null) return structured;
        } catch (RuntimeException ignored) {
            // 非标准或畸形 JSON 时降级为截断原文本
        }
        return truncate(raw, props.maxPreviewChars());
    }

    /** 创建流式响应增量采集器（O(maxPreviewChars) 有界内存）。 */
    public static StreamCollector newStreamCollector(TraceProperties properties, JsonMapper json) {
        TraceProperties props = properties == null ? TraceProperties.defaults() : properties;
        return new StreamCollector(props.storeRequestPreview(), props.maxPreviewChars(), json);
    }

    public static final class StreamCollector {
        private final boolean enabled;
        private final int budget;
        private final JsonMapper json;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private final Map<Integer, ToolCallAcc> toolCalls = new LinkedHashMap<>();
        private String stopReason;
        private double tokens;

        private StreamCollector(boolean enabled, int budget, JsonMapper json) {
            this.enabled = enabled;
            this.budget = budget;
            this.json = json;
        }

        public void onCanonicalEvent(CanonicalStreamEvent event) {
            if (event == null) return;
            switch (event) {
                case CanonicalStreamEvent.TextDelta(String delta) -> append(text, delta, budget);
                case CanonicalStreamEvent.ReasoningDelta(String delta) -> append(reasoning, delta, budget / 2);
                case CanonicalStreamEvent.ToolCallStart(int index, String id, String name) ->
                        toolCall(index).setMeta(id, name);
                case CanonicalStreamEvent.ToolCallArgsDelta(int index, String id, String name, String argsDelta) -> {
                    ToolCallAcc acc = toolCall(index);
                    acc.setMeta(id, name);
                    appendArgs(acc, argsDelta);
                }
                case CanonicalStreamEvent.ToolCallComplete(int index, String id, String name, JsonNode arguments) -> {
                    ToolCallAcc acc = toolCall(index);
                    acc.setMeta(id, name);
                    if (arguments != null && !arguments.isNull()) {
                        appendArgs(acc, arguments.toString());
                    }
                }
                case CanonicalStreamEvent.MessageEnd(StopReason reason) -> {
                    if (reason != null) stopReason = reason.name().toLowerCase();
                }
                default -> {}
            }
        }

        /** 解析同协议直通 SSE 的单条 {@code data:} JSON 负载并增量聚合正文、思考与工具调用；返回解析结果供调用方复用，非 JSON 返回 null。 */
        public JsonNode onRawSseData(String jsonData) {
            if (jsonData == null || jsonData.isBlank() || "[DONE]".equals(jsonData)) return null;
            JsonNode node;
            try {
                node = json.readTree(jsonData);
            } catch (JacksonException e) {
                return null;
            }
            if (node.isObject()) collect(node);
            return node;
        }

        private void collect(JsonNode node) {

            // 1. OpenAI Chat Completions chunk
            JsonNode choices = node.path("choices");
            if (choices.isArray() && !choices.isEmpty()) {
                JsonNode first = choices.get(0);
                String finish = first.path("finish_reason").asString("");
                if (!finish.isEmpty()) stopReason = finish;
                JsonNode delta = first.path("delta");
                if (delta.isObject()) {
                    append(text, delta.path("content").asString(""), budget);
                    String r = delta.path("reasoning_content").asString("");
                    if (r.isEmpty()) r = delta.path("reasoning").asString("");
                    append(reasoning, r, budget / 2);
                    JsonNode tcs = delta.path("tool_calls");
                    if (tcs.isArray()) {
                        for (JsonNode tc : tcs) {
                            int idx = tc.path("index").asInt(toolCalls.size());
                            ToolCallAcc acc = toolCall(idx);
                            acc.setMeta(tc.path("id").asString(""), tc.path("function").path("name").asString(""));
                            appendArgs(acc, tc.path("function").path("arguments").asString(""));
                        }
                    }
                }
                return;
            }

            // 2. Anthropic Messages & OpenAI Responses SSE events
            String type = node.path("type").asString("");
            switch (type) {
                case "content_block_start" -> {
                    int idx = node.path("index").asInt(toolCalls.size());
                    JsonNode block = node.path("content_block");
                    String bType = block.path("type").asString("");
                    if ("tool_use".equals(bType)) {
                        toolCall(idx).setMeta(block.path("id").asString(""), block.path("name").asString(""));
                    } else if ("text".equals(bType)) {
                        append(text, block.path("text").asString(""), budget);
                    } else if ("thinking".equals(bType)) {
                        append(reasoning, block.path("thinking").asString(""), budget / 2);
                    }
                }
                case "content_block_delta" -> {
                    int idx = node.path("index").asInt(0);
                    JsonNode delta = node.path("delta");
                    String dType = delta.path("type").asString("");
                    switch (dType) {
                        case "text_delta" -> append(text, delta.path("text").asString(""), budget);
                        case "thinking_delta" -> append(reasoning, delta.path("thinking").asString(""), budget / 2);
                        case "input_json_delta" ->
                                appendArgs(toolCall(idx), delta.path("partial_json").asString(""));
                        default -> {}
                    }
                }
                case "message_delta" -> {
                    String sr = node.path("delta").path("stop_reason").asString("");
                    if (!sr.isEmpty()) stopReason = sr;
                }
                case "response.output_text.delta" -> append(text, node.path("delta").asString(""), budget);
                case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
                        append(reasoning, node.path("delta").asString(""), budget / 2);
                case "response.output_item.added" -> {
                    JsonNode item = node.path("item");
                    if ("function_call".equals(item.path("type").asString(""))) {
                        int idx = node.path("output_index").asInt(toolCalls.size());
                        toolCall(idx).setMeta(item.path("call_id").asString(""), item.path("name").asString(""));
                    }
                }
                case "response.function_call_arguments.delta" -> {
                    int idx = node.path("output_index").asInt(0);
                    appendArgs(toolCall(idx), node.path("delta").asString(""));
                }
                case "response.completed", "response.incomplete" -> {
                    String status = node.path("response").path("status").asString("");
                    if (!status.isEmpty()) stopReason = status;
                }
                default -> {}
            }
        }

        public String finish() {
            if (!enabled) return null;
            ArrayNode tcArr = JsonNodeFactory.instance.arrayNode();
            for (ToolCallAcc acc : toolCalls.values()) {
                if (tcArr.size() >= MAX_TOOL_CALLS) break;
                ObjectNode obj = tcArr.addObject();
                if (acc.id != null && !acc.id.isEmpty()) obj.put("id", acc.id);
                if (acc.name != null && !acc.name.isEmpty()) obj.put("name", acc.name);
                if (!acc.args.isEmpty()) obj.put("arguments", acc.args.toString());
            }
            return serializePreview(text.toString(), reasoning.toString(), tcArr, stopReason, budget, json);
        }

        /** 已收到的输出内容（正文、思考、工具参数）估算 Token 数，不受预览长度上限影响。 */
        public double estimatedTokens() {
            return tokens;
        }

        private void append(StringBuilder target, String chunk, int limit) {
            tokens += TokenEstimator.ofText(chunk);
            if (enabled) appendBounded(target, chunk, limit);
        }

        private void appendArgs(ToolCallAcc acc, String chunk) {
            tokens += TokenEstimator.ofText(chunk);
            if (enabled) acc.appendArgs(chunk, Math.min(2048, budget / 4));
        }

        private ToolCallAcc toolCall(int index) {
            if (toolCalls.size() >= MAX_TOOL_CALLS && !toolCalls.containsKey(index)) {
                return ToolCallAcc.NOOP;
            }
            return toolCalls.computeIfAbsent(index, _ -> new ToolCallAcc());
        }
    }

    private static final class ToolCallAcc {
        static final ToolCallAcc NOOP = new ToolCallAcc();
        String id;
        String name;
        final StringBuilder args = new StringBuilder();

        void setMeta(String id, String name) {
            if (this == NOOP) return;
            if (id != null && !id.isEmpty()) this.id = id;
            if (name != null && !name.isEmpty()) this.name = name;
        }

        void appendArgs(String delta, int maxLen) {
            if (this == NOOP) return;
            appendBounded(args, delta, maxLen);
        }
    }

    private static String serializePreview(String text, String reasoning, ArrayNode toolCalls,
                                           String stopReason, int budget, JsonMapper json) {
        boolean hasText = text != null && !text.isEmpty();
        boolean hasReasoning = reasoning != null && !reasoning.isEmpty();
        boolean hasTools = toolCalls != null && !toolCalls.isEmpty();
        if (!hasText && !hasReasoning && !hasTools && (stopReason == null || stopReason.isEmpty())) {
            return null;
        }
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        if (hasText) out.put("text", text);
        if (hasReasoning) out.put("reasoning", reasoning);
        if (hasTools) out.set("toolCalls", toolCalls);
        if (stopReason != null && !stopReason.isEmpty()) out.put("stopReason", stopReason);
        String raw = json.writeValueAsString(out);
        return truncate(raw, budget);
    }

    private static void appendBounded(StringBuilder sb, String chunk, int limit) {
        if (chunk == null || chunk.isEmpty() || sb.length() >= limit) return;
        int remain = limit - sb.length();
        sb.append(chunk.length() <= remain ? chunk : chunk.substring(0, remain));
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) return s;
        return s.substring(0, maxLen) + "... [truncated, total " + s.length() + " chars]";
    }
}
