package com.lynn.gateway.relay;

import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.ContentPart;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 降级与故障切换时的请求兼容清洗层：
 * <ul>
 *   <li>主路首次同协议直通（{@code !channelSwitched && !modelSwitched}）零修改、零拷贝，完整保留思考签名与 Prompt Cache；</li>
 *   <li>同模型切渠道（{@code channelSwitched}）：剥离强绑定原渠道/原账号的思考签名、{@code redacted_thinking}、
 *       {@code previous_response_id}、{@code encrypted_content} 与渠道绑定 item ID，防止切渠道直接 400；</li>
 *   <li>跨模型降级（{@code modelSwitched}）：在切渠道清洗基础上进一步移除模型专有推理/思考参数、不兼容 beta 特性，
 *       统一 {@code max_completion_tokens → max_tokens}，并在跨协议目标为 OpenAI 家族时对超长 {@code tool_call_id} 做成对安全缩短。</li>
 * </ul>
 */
public final class FallbackRequestSanitizer {
    /** OpenAI 家族 API 对 tool_call_id 的最大长度硬限制。 */
    private static final int OPENAI_MAX_TOOL_CALL_ID_LEN = 40;

    /** OpenAI Chat 跨模型降级时应剥离的模型/厂商专有顶层参数。 */
    private static final Set<String> OPENAI_CHAT_MODEL_SPECIFIC_KEYS = Set.of(
            "reasoning_effort",
            "reasoning",
            "thinking",
            "enable_thinking",
            "thinking_budget",
            "thinking_level",
            "modalities",
            "prediction",
            "audio",
            "web_search_options",
            "extra_body",
            "provider");

    /** 跨协议降级时应从 CanonicalRequest.extraParams 剔除的专有参数。 */
    private static final Set<String> CROSS_PROTOCOL_UNSAFE_EXTRA_KEYS = Set.of(
            "thinking",
            "enable_thinking",
            "thinking_budget",
            "thinking_level",
            "reasoning",
            "reasoning_effort",
            "previous_response_id",
            "include",
            "provider",
            "cache_control",
            "thought_signature",
            "thoughtSignature",
            "web_search_options",
            "extra_body",
            "modalities",
            "prediction",
            "audio",
            "store",
            "metadata");

    /** Anthropic 跨渠道/跨模型降级时需过滤的思考/模型专有 anthropic-beta 前缀。 */
    private static final List<String> UNSAFE_ANTHROPIC_BETA_PREFIXES = List.of(
            "interleaved-thinking",
            "extended-thinking",
            "thinking-",
            "context-1m",
            "effort-",
            "output-128k");

    private FallbackRequestSanitizer() {}

    /** 清洗后的直通请求体与触发的清洗项列表（供诊断观测）。 */
    public record SanitizedBody(ObjectNode body, List<String> actions) {
        public boolean modified() {
            return !actions.isEmpty();
        }
    }

    /**
     * 对同协议直通请求体做兼容清洗（绝不修改入参 {@code preparedBody} 中的原始嵌套对象）。
     */
    public static SanitizedBody sanitizePassthroughBody(Protocol protocol,
                                                        ObjectNode preparedBody,
                                                        boolean channelSwitched,
                                                        boolean modelSwitched) {
        if (preparedBody == null || (!channelSwitched && !modelSwitched)) {
            return new SanitizedBody(preparedBody, List.of());
        }
        ObjectNode copy = preparedBody.deepCopy();
        Set<String> actions = new LinkedHashSet<>();

        switch (protocol) {
            case ANTHROPIC -> sanitizeAnthropicBody(copy, modelSwitched, actions);
            case OPENAI_RESPONSES -> sanitizeOpenAiResponsesBody(copy, modelSwitched, actions);
            case OPENAI, DEEPSEEK, GLM -> sanitizeOpenAiChatBody(copy, modelSwitched, actions);
            case GEMINI -> sanitizeGeminiBody(copy, modelSwitched, actions);
        }

        return new SanitizedBody(copy, List.copyOf(actions));
    }

    /**
     * 清洗透传给上游的客户端请求头（当前主要处理 Anthropic 跨渠道/跨模型时的 {@code anthropic-beta} 头）。
     */
    public static HttpServletRequest sanitizeClientRequest(Protocol protocol,
                                                           HttpServletRequest original,
                                                           boolean channelSwitched,
                                                           boolean modelSwitched) {
        if (original == null || (!channelSwitched && !modelSwitched)) {
            return original;
        }
        if (protocol != Protocol.ANTHROPIC) {
            return original;
        }
        String rawBeta = original.getHeader("anthropic-beta");
        if (rawBeta == null || rawBeta.isBlank()) {
            return original;
        }
        String filtered = filterAnthropicBeta(rawBeta);
        if (rawBeta.equals(filtered)) {
            return original;
        }
        return new BetaOverrideRequest(original, filtered);
    }

    /**
     * 对跨协议转发的统一 {@link CanonicalRequest} 做降级兼容清洗。
     */
    public static CanonicalRequest sanitizeCanonicalRequest(CanonicalRequest request,
                                                            Protocol targetProtocol,
                                                            boolean channelSwitched,
                                                            boolean modelSwitched) {
        if (request == null || (!channelSwitched && !modelSwitched)) {
            return request;
        }

        // 1. 清洗 extraParams 中跨模型/跨厂商不兼容的专有字段
        Map<String, JsonNode> cleanedExtra = new HashMap<>();
        for (Map.Entry<String, JsonNode> e : request.extraParams().entrySet()) {
            if (!CROSS_PROTOCOL_UNSAFE_EXTRA_KEYS.contains(e.getKey())) {
                cleanedExtra.put(e.getKey(), e.getValue());
            }
        }

        // 2. 剥离历史消息中的 ReasoningPart，并在目标为 OpenAI 家族时对超长 tool_call_id 做成对确定性缩短
        boolean shortenToolIds = isOpenAiFamily(targetProtocol);
        Map<String, String> toolIdMap = shortenToolIds ? new HashMap<>() : null;
        List<CanonicalMessage> cleanedMessages = new ArrayList<>(request.messages().size());
        for (CanonicalMessage msg : request.messages()) {
            List<ContentPart> parts = new ArrayList<>(msg.parts().size());
            for (ContentPart part : msg.parts()) {
                if (part instanceof ContentPart.ReasoningPart) {
                    continue;
                }
                if (shortenToolIds && part instanceof ContentPart.ToolCallPart tc) {
                    String mappedId = normalizeOpenAiToolCallId(tc.id(), toolIdMap);
                    parts.add(mappedId.equals(tc.id()) ? tc : new ContentPart.ToolCallPart(mappedId, tc.name(), tc.arguments()));
                } else if (shortenToolIds && part instanceof ContentPart.ToolResultPart tr) {
                    String mappedId = normalizeOpenAiToolCallId(tr.toolCallId(), toolIdMap);
                    parts.add(mappedId.equals(tr.toolCallId())
                            ? tr
                            : new ContentPart.ToolResultPart(mappedId, tr.name(), tr.content(), tr.isError()));
                } else {
                    parts.add(part);
                }
            }
            if (!parts.isEmpty()) {
                cleanedMessages.add(new CanonicalMessage(msg.role(), parts));
            }
        }

        return new CanonicalRequest(
                request.model(),
                request.stream(),
                request.systemMessages(),
                cleanedMessages,
                request.tools(),
                request.toolChoice(),
                request.temperature(),
                request.topP(),
                request.maxTokens(),
                request.stopSequences(),
                cleanedExtra,
                modelSwitched
                        ? new CanonicalRequest.Options(request.options().responseFormat(), null, request.options().parallelToolCalls())
                        : request.options());
    }

    // ---------- 各协议直通清洗实现 ----------

    private static void sanitizeAnthropicBody(ObjectNode body, boolean modelSwitched, Set<String> actions) {
        boolean strippedThinkingBlocks = false;
        JsonNode messagesNode = body.get("messages");
        if (messagesNode instanceof ArrayNode messages) {
            for (int i = 0; i < messages.size(); i++) {
                JsonNode msg = messages.get(i);
                if (!(msg instanceof ObjectNode msgObj)) continue;
                JsonNode contentNode = msgObj.get("content");
                if (!(contentNode instanceof ArrayNode blocks)) continue;

                ArrayNode kept = JsonNodeFactory.instance.arrayNode();
                boolean changed = false;
                for (JsonNode block : blocks) {
                    String type = block.path("type").asString("");
                    if ("thinking".equals(type) || "redacted_thinking".equals(type)) {
                        changed = true;
                        strippedThinkingBlocks = true;
                        continue;
                    }
                    kept.add(block);
                }
                if (changed) {
                    // 防止整条 assistant 消息清空后触发 Anthropic content 不能为空的 400
                    if (kept.isEmpty()) {
                        kept.addObject().put("type", "text").put("text", " ");
                    }
                    msgObj.set("content", kept);
                }
            }
        }

        if (strippedThinkingBlocks) {
            actions.add("strip_anthropic_thinking_signatures");
        }
        // 只要剥离了历史 thinking 签名块（否则 tool_use 循环中会因缺少合法 thinking 块报错），或发生了跨模型降级，均关闭顶层 thinking
        if ((strippedThinkingBlocks || modelSwitched) && body.remove("thinking") != null) {
            actions.add("strip_top_level_thinking");
        }
        if (modelSwitched && body.get("output_config") instanceof ObjectNode outCfg) {
            if (outCfg.remove("effort") != null) {
                actions.add("strip_output_effort");
                if (outCfg.isEmpty()) {
                    body.remove("output_config");
                }
            }
        }
    }

    private static void sanitizeOpenAiResponsesBody(ObjectNode body, boolean modelSwitched, Set<String> actions) {
        if (body.remove("previous_response_id") != null) {
            actions.add("strip_previous_response_id");
        }
        if (body.get("input") instanceof ArrayNode inputArr) {
            ArrayNode kept = JsonNodeFactory.instance.arrayNode();
            boolean changed = false;
            for (JsonNode item : inputArr) {
                if (!(item instanceof ObjectNode itemObj)) {
                    kept.add(item);
                    continue;
                }
                String type = itemObj.path("type").asString("");
                if ("reasoning".equals(type)) {
                    // reasoning 项携带的 encrypted_content 与原渠道/原模型强绑定，切渠道或切模型直接丢弃该推理项
                    changed = true;
                    actions.add("strip_responses_reasoning_items");
                    continue;
                }
                // 去除绑定在原账号/原响应会话上的 item id（保留 call_id 用于关联工具结果）
                if (itemObj.remove("id") != null) {
                    changed = true;
                    actions.add("strip_responses_item_ids");
                }
                kept.add(itemObj);
            }
            if (changed) {
                body.set("input", kept);
            }
        }
        if (body.get("include") instanceof ArrayNode incArr) {
            ArrayNode kept = JsonNodeFactory.instance.arrayNode();
            boolean removed = false;
            for (JsonNode n : incArr) {
                if ("reasoning.encrypted_content".equals(n.asString(""))) {
                    removed = true;
                } else {
                    kept.add(n);
                }
            }
            if (removed) {
                actions.add("strip_encrypted_reasoning_include");
                if (kept.isEmpty()) body.remove("include");
                else body.set("include", kept);
            }
        }
        if (modelSwitched) {
            if (body.remove("reasoning") != null) {
                actions.add("strip_responses_reasoning_param");
            }
            if (body.remove("store") != null) {
                actions.add("strip_responses_store");
            }
        }
    }

    private static void sanitizeOpenAiChatBody(ObjectNode body, boolean modelSwitched, Set<String> actions) {
        if (body.get("messages") instanceof ArrayNode messages) {
            for (JsonNode msg : messages) {
                if (!(msg instanceof ObjectNode msgObj)) continue;
                if (removeAny(msgObj, "thought_signature", "thoughtSignature", "signature", "extra_content")) {
                    actions.add("strip_thought_signatures");
                }
                if (msgObj.get("tool_calls") instanceof ArrayNode tcs) {
                    for (JsonNode tc : tcs) {
                        if (tc instanceof ObjectNode tcObj) {
                            if (removeAny(tcObj, "thought_signature", "thoughtSignature", "signature", "extra_content")) {
                                actions.add("strip_thought_signatures");
                            }
                        }
                    }
                }
                if (modelSwitched) {
                    if (removeAny(msgObj, "reasoning_content", "reasoning", "thinking")) {
                        actions.add("strip_history_reasoning");
                    }
                    if (msgObj.remove("cache_control") != null) {
                        actions.add("strip_cache_control");
                    }
                    if (msgObj.get("content") instanceof ArrayNode contentArr) {
                        for (JsonNode part : contentArr) {
                            if (part instanceof ObjectNode partObj) {
                                if (partObj.remove("cache_control") != null) {
                                    actions.add("strip_cache_control");
                                }
                                if (removeAny(partObj, "thought_signature", "thoughtSignature", "signature", "extra_content")) {
                                    actions.add("strip_thought_signatures");
                                }
                            }
                        }
                    }
                }
            }
        }

        if (modelSwitched) {
            for (String key : OPENAI_CHAT_MODEL_SPECIFIC_KEYS) {
                if (body.remove(key) != null) {
                    actions.add("strip_" + key);
                }
            }
            // 将仅新模型支持的 max_completion_tokens 归一化为通用 max_tokens
            JsonNode maxComp = body.remove("max_completion_tokens");
            if (maxComp != null && !maxComp.isNull()) {
                if (!body.has("max_tokens") || body.get("max_tokens").isNull()) {
                    body.set("max_tokens", maxComp);
                }
                actions.add("normalize_max_completion_tokens");
            }
        }
    }

    private static void sanitizeGeminiBody(ObjectNode body, boolean modelSwitched, Set<String> actions) {
        if (body.get("contents") instanceof ArrayNode contents) {
            for (JsonNode content : contents) {
                if (!(content instanceof ObjectNode contentObj)) continue;
                if (contentObj.get("parts") instanceof ArrayNode parts) {
                    ArrayNode kept = JsonNodeFactory.instance.arrayNode();
                    boolean changed = false;
                    for (JsonNode part : parts) {
                        if (part instanceof ObjectNode partObj) {
                            if (partObj.path("thought").asBoolean(false)) {
                                changed = true;
                                actions.add("strip_gemini_thoughts");
                                continue;
                            }
                            if (removeAny(partObj, "thoughtSignature", "thought_signature")) {
                                changed = true;
                                actions.add("strip_thought_signatures");
                            }
                        }
                        kept.add(part);
                    }
                    if (changed && !kept.isEmpty()) {
                        contentObj.set("parts", kept);
                    }
                }
            }
        }
        if (modelSwitched && body.get("generationConfig") instanceof ObjectNode genCfg) {
            if (genCfg.remove("thinkingConfig") != null) {
                actions.add("strip_gemini_thinking_config");
            }
        }
    }

    static String filterAnthropicBeta(String rawHeader) {
        List<String> kept = new ArrayList<>();
        for (String token : rawHeader.split(",")) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) continue;
            String lower = trimmed.toLowerCase(Locale.ROOT);
            boolean unsafe = UNSAFE_ANTHROPIC_BETA_PREFIXES.stream().anyMatch(lower::startsWith);
            if (!unsafe) {
                kept.add(trimmed);
            }
        }
        return String.join(",", kept);
    }

    private static boolean removeAny(ObjectNode obj, String... keys) {
        boolean removed = false;
        for (String k : keys) {
            if (obj.remove(k) != null) removed = true;
        }
        return removed;
    }

    private static boolean isOpenAiFamily(Protocol p) {
        return p == Protocol.OPENAI || p == Protocol.OPENAI_RESPONSES
                || p == Protocol.DEEPSEEK || p == Protocol.GLM;
    }

    private static String normalizeOpenAiToolCallId(String rawId, Map<String, String> map) {
        if (rawId == null || rawId.length() <= OPENAI_MAX_TOOL_CALL_ID_LEN) {
            return rawId == null ? "" : rawId;
        }
        return map.computeIfAbsent(rawId, id -> "call_" + Hashing.sha256Hex(id).substring(0, 32));
    }

    /** 仅覆写 anthropic-beta 请求头的轻量包装器（null/空串表示不再透传该头）。 */
    private static final class BetaOverrideRequest extends HttpServletRequestWrapper {
        private final String filteredBeta;

        BetaOverrideRequest(HttpServletRequest request, String filteredBeta) {
            super(request);
            this.filteredBeta = filteredBeta == null || filteredBeta.isBlank() ? null : filteredBeta;
        }

        @Override
        public String getHeader(String name) {
            if ("anthropic-beta".equalsIgnoreCase(name)) {
                return filteredBeta;
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if ("anthropic-beta".equalsIgnoreCase(name)) {
                return filteredBeta == null
                        ? Collections.emptyEnumeration()
                        : Collections.enumeration(List.of(filteredBeta));
            }
            return super.getHeaders(name);
        }
    }
}
