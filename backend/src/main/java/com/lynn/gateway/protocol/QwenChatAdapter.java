package com.lynn.gateway.protocol;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalToolChoice;
import com.lynn.gateway.protocol.ir.ContentPart;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 通义千问（阿里云百炼）对话适配，默认 Base URL {@code https://dashscope.aliyuncs.com/compatible-mode/v1}。
 * 差异见 https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions 。百炼上还托管了其他厂商的模型，
 * 只对千问成立的限制按模型名判断。
 */
@Component
public class QwenChatAdapter extends AbstractOpenAiChatAdapter {
    private static final Pattern QWEN = Pattern.compile("(^|/)(qwen|qwq|qvq)", Pattern.CASE_INSENSITIVE);
    private static final Pattern JSON_SCHEMA_MODELS = Pattern.compile("qwen(4|3\\.[78])", Pattern.CASE_INSENSITIVE);
    private static final Pattern EFFORT_MODELS = Pattern.compile("qwen(4|3\\.8|3\\.6-flash)", Pattern.CASE_INSENSITIVE);

    @Override
    public Protocol protocol() {
        return Protocol.QWEN;
    }

    @Override
    public String path() {
        return "/v1/chat/completions";
    }

    @Override
    public void prepare(ObjectNode body, boolean stream) {
        enableStreamUsage(body, stream);
    }

    /** 缓存写入有两个字段名，同时出现时是同一个数，不能相加。 */
    @Override
    public void readUsage(JsonNode node, Usage usage) {
        super.readUsage(node, usage);
        long created = node.path("usage").path("prompt_tokens_details").path("cache_creation_input_tokens").asLong(0);
        if (created > 0 && usage.cacheWrite == 0) {
            usage.cacheWrite = created;
            usage.input = Math.max(0, usage.input - created);
        }
    }

    /** 百炼的 insufficient_quota 是每分钟用量限流，与 OpenAI 的「余额用完」同名不同义；欠费用的是 Arrearage。 */
    @Override
    public String breakerError(String body) {
        return body.replace("insufficient_quota", "rate_limit").replace("exceeded your current quota", "rate limited");
    }

    @Override
    protected boolean echoesReasoning(CanonicalRequest request) {
        return request.messages().stream().flatMap(m -> m.parts().stream())
                .anyMatch(ContentPart.ReasoningPart.class::isInstance);
    }

    @Override
    protected void applyOptions(ObjectNode body, CanonicalRequest request) {
        super.applyOptions(body, request);
        boolean qwen = QWEN.matcher(request.model()).find();
        boolean modern = JSON_SCHEMA_MODELS.matcher(request.model()).find();
        CanonicalRequest.ResponseFormat format = request.options().responseFormat();
        if (format != null && (format.schema() == null || !modern)) {
            // json_object 还要求提示词里出现 JSON 字样，这里会一并补上
            applyJsonObjectOnly(body, request);
        }

        CanonicalToolChoice.Mode choice = request.toolChoice() == null ? null : request.toolChoice().mode();
        // 千问不支持强制调用任意工具，只能交给模型自己决定
        if (qwen && choice == CanonicalToolChoice.Mode.REQUIRED) body.remove("tool_choice");

        String effort = request.options().reasoningEffort();
        body.remove("reasoning_effort");
        // 指定工具、以及 3.7 之前的结构化输出，都只能在非思考模式下用
        if ("none".equals(effort)
                || qwen && (choice == CanonicalToolChoice.Mode.SPECIFIC || format != null && !modern)) {
            body.put("enable_thinking", false);
        } else if (effort != null && !body.has("thinking_budget")
                && (!qwen || EFFORT_MODELS.matcher(request.model()).find())) {
            body.put("reasoning_effort", switch (effort) {
                case "minimal" -> "low";
                case "xhigh" -> "max";
                default -> effort;
            });
        }
    }

    @Override
    protected void encodeFile(ObjectNode target, ContentPart.FilePart file) {
        throw MediaParts.unsupported("files");
    }
}
