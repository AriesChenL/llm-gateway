package com.lynn.gateway.protocol;

import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalToolChoice;
import com.lynn.gateway.protocol.ir.ContentPart;
import java.util.List;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

/**
 * Kimi（月之暗面）对话适配：国内站 {@code https://api.moonshot.cn}，国际站 {@code https://api.moonshot.ai}，两站的 Key 不通用。
 * 差异见 https://platform.kimi.com/docs/api/models-overview ，按始终开启思考的 K3 系列适配。
 */
@Component
public class KimiChatAdapter extends AbstractOpenAiChatAdapter {

    @Override
    public Protocol protocol() {
        return Protocol.KIMI;
    }

    @Override
    public String path() {
        return "/v1/chat/completions";
    }

    @Override
    public void prepare(ObjectNode body, boolean stream) {
        enableStreamUsage(body, stream);
    }

    @Override
    protected String maxTokensField(String model) {
        return "max_completion_tokens";
    }

    /** 每一轮的思考内容都必须回传，工具调用轮次缺了会直接 400。 */
    @Override
    protected boolean echoesReasoning(CanonicalRequest request) {
        return true;
    }

    /** 客户端没带回思考内容时的占位；空字符串会被当成缺失（LiteLLM 的 Kimi 适配同样用一个空格）。 */
    @Override
    protected String missingReasoning() {
        return " ";
    }

    @Override
    protected void applyOptions(ObjectNode body, CanonicalRequest request) {
        super.applyOptions(body, request);
        // 采样参数是固定值，传别的值会报错
        body.remove(List.of("temperature", "top_p", "n", "presence_penalty", "frequency_penalty"));

        String effort = request.options().reasoningEffort();
        if (effort != null) {
            body.put("reasoning_effort", switch (effort) {
                case "none", "minimal", "low" -> "low";
                case "xhigh", "max" -> "max";
                default -> "high";
            });
        }
        // 不写 strict 时 Kimi 默认严格校验 schema，OpenAI 默认不校验
        if (body.path("response_format").path("json_schema") instanceof ObjectNode schema && !schema.has("strict")) {
            schema.put("strict", false);
        }
        CanonicalToolChoice choice = request.toolChoice();
        if (choice != null && choice.mode() == CanonicalToolChoice.Mode.SPECIFIC) {
            // 思考时不能指定工具：只留下这一个工具再要求必须调用，效果相同
            body.withArray("tools").removeIf(t -> !choice.toolName().equals(t.at("/function/name").asString("")));
            body.put("tool_choice", "required");
        }
    }

    @Override
    protected void encodeFile(ObjectNode target, ContentPart.FilePart file) {
        throw MediaParts.unsupported("files");
    }
}
