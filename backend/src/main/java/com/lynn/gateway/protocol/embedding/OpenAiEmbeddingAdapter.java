package com.lynn.gateway.protocol.embedding;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ProtocolAdapter;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * OpenAI 及 OpenAI 兼容上游（含 OpenAI Chat / Responses、DeepSeek 及各类 OpenAI 兼容向量中转）的 Embeddings 直通适配器。
 * <ul>
 *   <li>上游路径：{@code POST /v1/embeddings}（经 {@code UpstreamUrls} 自动去重末尾版本段）</li>
 *   <li>透传 {@code input}、{@code encoding_format}、{@code dimensions}、{@code user} 等全部字段</li>
 *   <li>从响应 {@code usage.prompt_tokens}（兜底 {@code total_tokens}）提取输入 token 计费</li>
 * </ul>
 */
@Component
public class OpenAiEmbeddingAdapter implements EmbeddingAdapter {
    private static final Set<Protocol> SUPPORTED = Set.of(
            Protocol.OPENAI, Protocol.OPENAI_RESPONSES, Protocol.DEEPSEEK);

    @Override
    public Set<Protocol> supportedProtocols() {
        return SUPPORTED;
    }

    @Override
    public String upstreamPath(ProtocolAdapter upstreamProtocol, String upstreamModel) {
        return "/v1/embeddings";
    }

    @Override
    public ObjectNode buildRequest(ObjectNode ingressBody, String upstreamModel) {
        return copyWithModel(ingressBody, upstreamModel);
    }

    @Override
    public byte[] transformResponse(byte[] upstreamBody, ObjectNode ingressBody, String externalModel,
                                    Usage usage, JsonMapper json) {
        readOpenAiEmbeddingUsage(upstreamBody, usage, json);
        return upstreamBody;
    }

    @Override
    public ObjectNode probeBody(String upstreamModel) {
        return JsonNodeFactory.instance.objectNode()
                .put("model", upstreamModel)
                .put("input", "ping");
    }

    static ObjectNode copyWithModel(ObjectNode ingressBody, String upstreamModel) {
        ObjectNode copy = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> e : ingressBody.properties()) {
            copy.set(e.getKey(), e.getValue());
        }
        copy.put("model", upstreamModel);
        return copy;
    }

    static void readOpenAiEmbeddingUsage(byte[] body, Usage usage, JsonMapper json) {
        if (body == null || body.length == 0) return;
        try {
            JsonNode root = json.readTree(body);
            JsonNode u = root.path("usage");
            if (!u.isObject()) return;
            long prompt = u.path("prompt_tokens").isNumber()
                    ? u.get("prompt_tokens").asLong(0)
                    : u.path("total_tokens").asLong(0);
            usage.input = Math.max(0, prompt);
            usage.output = 0;
            usage.cacheRead = 0;
            usage.cacheWrite = 0;
        } catch (JacksonException ignored) {
            // 记账解析失败不影响已成功返回的向量结果
        }
    }
}
