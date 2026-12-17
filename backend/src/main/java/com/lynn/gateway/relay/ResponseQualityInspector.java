package com.lynn.gateway.relay;

import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP 200 响应内容质量检测器：用于在自定义降级路径开启「空响应降级」或「拒答/安全拦截降级」时，
 * 统一识别各协议非流式与流式响应中的空输出、协议级拒答标志（{@code content_filter}/{@code refusal}/{@code SAFETY}）
 * 以及用户自定义的拒答关键词。
 */
public final class ResponseQualityInspector {
    /** 流式启用拒答关键词检测时，最多在前置首段缓冲的字符窗口大小（超出后立即放行实时流式输出）。 */
    public static final int STREAM_KEYWORD_WINDOW_CHARS = 256;

    public static final String REASON_EMPTY = "empty_response_fallback";
    public static final String REASON_REFUSAL = "refusal_fallback";

    private ResponseQualityInspector() {}

    public enum Verdict {
        ACCEPT,
        EMPTY_RESPONSE,
        REFUSAL
    }

    public record InspectionResult(Verdict verdict, String fallbackReasonCode, String detail) {
        public static InspectionResult accept() {
            return new InspectionResult(Verdict.ACCEPT, null, null);
        }

        public static InspectionResult emptyResponse() {
            return new InspectionResult(Verdict.EMPTY_RESPONSE, REASON_EMPTY, "空响应触发降级");
        }

        public static InspectionResult refusal(String detail) {
            return new InspectionResult(Verdict.REFUSAL, REASON_REFUSAL, "拒答触发降级：" + detail);
        }

        public boolean rejected() {
            return verdict != Verdict.ACCEPT;
        }
    }

    /** 检测统一 IR 非流式响应（SDK 路径）。 */
    public static InspectionResult inspectCanonical(CanonicalResponse response,
                                                    FallbackPolicy.FallbackTriggers triggers) {
        if (triggers == null || !triggers.needsResponseInspection()) {
            return InspectionResult.accept();
        }
        if (response == null) {
            return triggers.onEmptyResponse() ? InspectionResult.emptyResponse() : InspectionResult.accept();
        }
        if (triggers.onRefusal() && response.stopReason() == StopReason.CONTENT_FILTER) {
            return InspectionResult.refusal("content_filter");
        }

        boolean hasToolCall = false;
        StringBuilder text = new StringBuilder();
        for (ContentPart part : response.content()) {
            if (part instanceof ContentPart.ToolCallPart) {
                hasToolCall = true;
            } else if (part instanceof ContentPart.TextPart tp && tp.text() != null) {
                text.append(tp.text());
            }
        }
        return evaluateTextAndTools(text.toString(), hasToolCall, triggers);
    }

    /** 检测同协议直通的非流式原始 JSON 响应。 */
    public static InspectionResult inspectRawJson(byte[] body,
                                                  ProtocolAdapter adapter,
                                                  String externalModel,
                                                  FallbackPolicy.FallbackTriggers triggers,
                                                  JsonMapper json) {
        if (triggers == null || !triggers.needsResponseInspection()) {
            return InspectionResult.accept();
        }
        if (body == null || body.length == 0) {
            return triggers.onEmptyResponse() ? InspectionResult.emptyResponse() : InspectionResult.accept();
        }
        String rawText = new String(body, StandardCharsets.UTF_8).trim();
        if (rawText.isEmpty()) {
            return triggers.onEmptyResponse() ? InspectionResult.emptyResponse() : InspectionResult.accept();
        }

        JsonNode root;
        try {
            root = json.readTree(rawText);
        } catch (JacksonException e) {
            return InspectionResult.accept();
        }

        if (triggers.onRefusal()) {
            String nativeRefusal = detectNativeRefusal(root);
            if (nativeRefusal != null) {
                return InspectionResult.refusal(nativeRefusal);
            }
        }

        CanonicalResponse decoded = adapter.decodeResponse(root, externalModel);
        return inspectCanonical(decoded, triggers);
    }

    /** 提取非流式原始 JSON 中的厂商原生拒答/安全拦截信号（返回 null 表示未命中）。 */
    public static String detectNativeRefusal(JsonNode root) {
        if (root == null || !root.isObject()) return null;

        // OpenAI Chat Completions: choices[0].finish_reason == "content_filter" 或 choices[0].message.refusal 非空
        JsonNode choices = root.path("choices");
        if (choices.isArray() && !choices.isEmpty()) {
            JsonNode first = choices.get(0);
            String finishReason = first.path("finish_reason").asString("");
            if ("content_filter".equalsIgnoreCase(finishReason) || "refusal".equalsIgnoreCase(finishReason)) {
                return finishReason;
            }
            String refusal = first.path("message").path("refusal").asString("");
            if (!refusal.isBlank()) {
                return "message.refusal";
            }
        }

        // Anthropic Messages: stop_reason == "refusal"
        String stopReason = root.path("stop_reason").asString("");
        if ("refusal".equalsIgnoreCase(stopReason) || "content_filter".equalsIgnoreCase(stopReason)) {
            return stopReason;
        }

        // OpenAI Responses API: incomplete_details.reason == "content_filter" 或 output[*].content[*].type == "refusal"
        String incompleteReason = root.path("incomplete_details").path("reason").asString("");
        if ("content_filter".equalsIgnoreCase(incompleteReason)) {
            return "content_filter";
        }
        JsonNode output = root.path("output");
        if (output.isArray()) {
            for (JsonNode item : output) {
                if ("refusal".equalsIgnoreCase(item.path("type").asString(""))) {
                    return "output.refusal";
                }
                JsonNode content = item.path("content");
                if (content.isArray()) {
                    for (JsonNode part : content) {
                        if ("refusal".equalsIgnoreCase(part.path("type").asString(""))
                                || !part.path("refusal").asString("").isBlank()) {
                            return "content.refusal";
                        }
                    }
                }
            }
        }

        // Gemini GenerateContent: promptFeedback.blockReason 或 candidates[0].finishReason == SAFETY/PROHIBITED_CONTENT
        String blockReason = root.path("promptFeedback").path("blockReason").asString("");
        if (!blockReason.isBlank() && !"BLOCK_REASON_UNSPECIFIED".equalsIgnoreCase(blockReason)) {
            return blockReason;
        }
        JsonNode candidates = root.path("candidates");
        if (candidates.isArray() && !candidates.isEmpty()) {
            String gemFinish = candidates.get(0).path("finishReason").asString("");
            if (isGeminiSafetyFinish(gemFinish)) {
                return gemFinish;
            }
        }
        return null;
    }

    /** 检测单帧 SSE 原始 JSON 中的拒答标志、文本片段或工具调用信号（供同协议流式门控使用）。 */
    public static StreamSignal inspectRawStreamEvent(JsonNode node) {
        if (node == null || !node.isObject()) return StreamSignal.NONE;

        String refusal = null;
        boolean hasToolCall = false;
        StringBuilder text = new StringBuilder();

        // OpenAI Chat chunk
        JsonNode choices = node.path("choices");
        if (choices.isArray() && !choices.isEmpty()) {
            JsonNode first = choices.get(0);
            String finish = first.path("finish_reason").asString("");
            if ("content_filter".equalsIgnoreCase(finish) || "refusal".equalsIgnoreCase(finish)) {
                refusal = finish;
            }
            JsonNode delta = first.path("delta");
            if (delta.isObject()) {
                String deltaRefusal = delta.path("refusal").asString("");
                if (!deltaRefusal.isBlank()) {
                    refusal = "delta.refusal";
                }
                String content = delta.path("content").asString("");
                if (!content.isEmpty()) {
                    text.append(content);
                }
                if (delta.path("tool_calls").isArray() && !delta.path("tool_calls").isEmpty()) {
                    hasToolCall = true;
                }
            }
        }

        // Anthropic Messages SSE events
        String type = node.path("type").asString("");
        switch (type) {
            case "content_block_start" -> {
                String blockType = node.path("content_block").path("type").asString("");
                if ("tool_use".equals(blockType)) hasToolCall = true;
                else if ("text".equals(blockType)) {
                    String t = node.path("content_block").path("text").asString("");
                    if (!t.isEmpty()) text.append(t);
                }
            }
            case "content_block_delta" -> {
                JsonNode delta = node.path("delta");
                String deltaType = delta.path("type").asString("");
                if ("text_delta".equals(deltaType)) {
                    String t = delta.path("text").asString("");
                    if (!t.isEmpty()) text.append(t);
                } else if ("input_json_delta".equals(deltaType)) {
                    hasToolCall = true;
                }
            }
            case "message_delta" -> {
                String stop = node.path("delta").path("stop_reason").asString("");
                if ("refusal".equalsIgnoreCase(stop) || "content_filter".equalsIgnoreCase(stop)) {
                    refusal = stop;
                }
            }
            // OpenAI Responses SSE events
            case "response.output_text.delta" -> {
                String d = node.path("delta").asString("");
                if (!d.isEmpty()) text.append(d);
            }
            case "response.refusal.delta", "response.refusal.done" -> refusal = type;
            case "response.function_call_arguments.delta", "response.function_call_arguments.done" -> hasToolCall = true;
            case "response.output_item.added", "response.output_item.done" -> {
                String itemType = node.path("item").path("type").asString("");
                if ("function_call".equals(itemType)) hasToolCall = true;
                else if ("refusal".equals(itemType)) refusal = "output.refusal";
            }
            case "response.incomplete", "response.completed" -> {
                String incReason = node.path("response").path("incomplete_details").path("reason").asString("");
                if ("content_filter".equalsIgnoreCase(incReason)) {
                    refusal = "content_filter";
                }
            }
            default -> {}
        }

        return new StreamSignal(text.toString(), hasToolCall, refusal);
    }

    public record StreamSignal(String text, boolean hasToolCall, String refusalDetail) {
        public static final StreamSignal NONE = new StreamSignal("", false, null);
    }

    /**
     * 流式响应首段质量门控状态机：在确定响应非空且未触发拒答前缓冲帧，一旦确认合格立即放行后续所有帧实时透传；
     * 若命中空响应或拒答条件则在响应头尚未提交前直接判否，便于上游无感知降级。
     */
    public static final class StreamQualityGate {
        private final FallbackPolicy.FallbackTriggers triggers;
        private final boolean checkKeywords;
        private final StringBuilder textBuffer = new StringBuilder();
        private boolean hasSubstantiveText;
        private boolean hasToolCall;
        private String refusalDetail;
        private boolean released;

        public StreamQualityGate(FallbackPolicy.FallbackTriggers triggers) {
            this.triggers = triggers;
            this.checkKeywords = triggers != null
                    && triggers.onRefusal()
                    && !triggers.resolvedRefusalKeywords().isEmpty();
        }

        public boolean released() {
            return released;
        }

        /** 处理 SDK 统一流式事件，若命中拒答立即抛出 {@link ResponseFallbackTriggeredException}。 */
        public void onCanonicalEvent(CanonicalStreamEvent event) {
            if (released || event == null) return;
            switch (event) {
                case CanonicalStreamEvent.TextDelta(String text) -> onText(text);
                case CanonicalStreamEvent.ToolCallStart _,
                     CanonicalStreamEvent.ToolCallArgsDelta _,
                     CanonicalStreamEvent.ToolCallComplete _ -> onToolCall();
                case CanonicalStreamEvent.MessageEnd(StopReason reason) -> {
                    if (reason == StopReason.CONTENT_FILTER) {
                        onRefusal("content_filter");
                    }
                }
                default -> {}
            }
        }

        /** 处理同协议直通 SSE 帧解析信号，若命中拒答立即抛出 {@link ResponseFallbackTriggeredException}。 */
        public void onSignal(StreamSignal signal) {
            if (released || signal == null) return;
            if (signal.refusalDetail() != null) {
                onRefusal(signal.refusalDetail());
            }
            if (signal.hasToolCall()) {
                onToolCall();
            }
            if (signal.text() != null && !signal.text().isEmpty()) {
                onText(signal.text());
            }
        }

        private void onRefusal(String detail) {
            this.refusalDetail = detail;
            if (triggers.onRefusal()) {
                throw new ResponseFallbackTriggeredException(REASON_REFUSAL, "拒答触发降级：" + detail);
            }
        }

        private void onToolCall() {
            this.hasToolCall = true;
            this.released = true;
        }

        private void onText(String delta) {
            if (delta == null || delta.isEmpty()) return;
            if (!hasSubstantiveText && !delta.isBlank()) {
                hasSubstantiveText = true;
            }
            if (checkKeywords) {
                int remaining = STREAM_KEYWORD_WINDOW_CHARS - textBuffer.length();
                if (remaining > 0) {
                    textBuffer.append(delta.length() <= remaining ? delta : delta.substring(0, remaining));
                }
                String matched = matchRefusalKeyword(textBuffer.toString(), triggers.resolvedRefusalKeywords());
                if (matched != null) {
                    throw new ResponseFallbackTriggeredException(REASON_REFUSAL, "拒答触发降级：命中关键词「" + matched + "」");
                }
                if (textBuffer.length() >= STREAM_KEYWORD_WINDOW_CHARS && hasSubstantiveText) {
                    released = true;
                }
            } else if (hasSubstantiveText) {
                // 未配置关键词时，只要收到首个非空白正文即刻放行实时流式输出
                released = true;
            }
        }

        /** 上游流结束时若仍处于缓冲态，执行最终空响应/拒答判定；通过后标记放行。 */
        public void onStreamEnd() {
            if (released) return;
            if (refusalDetail != null && triggers.onRefusal()) {
                throw new ResponseFallbackTriggeredException(REASON_REFUSAL, "拒答触发降级：" + refusalDetail);
            }
            InspectionResult result = evaluateTextAndTools(textBuffer.toString(), hasToolCall, triggers);
            if (result.rejected()) {
                throw new ResponseFallbackTriggeredException(result.fallbackReasonCode(), result.detail());
            }
            released = true;
        }
    }

    static InspectionResult evaluateTextAndTools(String text,
                                                 boolean hasToolCall,
                                                 FallbackPolicy.FallbackTriggers triggers) {
        if (!hasToolCall && (text == null || text.isBlank())) {
            if (triggers.onEmptyResponse()) {
                return InspectionResult.emptyResponse();
            }
            return InspectionResult.accept();
        }
        if (triggers.onRefusal() && !hasToolCall && text != null && !text.isBlank()) {
            String matched = matchRefusalKeyword(text, triggers.resolvedRefusalKeywords());
            if (matched != null) {
                return InspectionResult.refusal("命中关键词「" + matched + "」");
            }
        }
        return InspectionResult.accept();
    }

    static String matchRefusalKeyword(String text, List<String> keywords) {
        if (text == null || text.isBlank() || keywords == null || keywords.isEmpty()) return null;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String kw : keywords) {
            if (kw == null || kw.isBlank()) continue;
            if (lower.contains(kw.toLowerCase(Locale.ROOT))) {
                return kw;
            }
        }
        return null;
    }

    private static boolean isGeminiSafetyFinish(String finishReason) {
        if (finishReason == null || finishReason.isBlank()) return false;
        return switch (finishReason.toUpperCase(Locale.ROOT)) {
            case "SAFETY", "RECITATION", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "IMAGE_SAFETY" -> true;
            default -> false;
        };
    }
}
