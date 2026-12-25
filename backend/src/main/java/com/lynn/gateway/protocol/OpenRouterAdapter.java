package com.lynn.gateway.protocol;

import java.util.List;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * OpenRouter（{@code https://openrouter.ai/api/v1}）：Chat、Responses、Messages 三种接口它都原生提供，
 * 所以按调用方使用的协议原样转发，缓存标记、思考签名与 {@code provider} 路由参数都不会丢。
 */
@Component
public class OpenRouterAdapter extends AbstractOpenAiChatAdapter {

    @Override
    public Protocol protocol() {
        return Protocol.OPENROUTER;
    }

    @Override
    public ProtocolAdapter forIngress(ProtocolAdapter ingress) {
        return ingress;
    }

    @Override
    public String path() {
        return "/v1/chat/completions";
    }

    @Override
    public void prepare(ObjectNode body, boolean stream) {
        enableStreamUsage(body, stream);
    }

    /** 默认只列对话模型，这里把网关支持的向量与决策模型一起列出来。 */
    @Override
    public String modelsPath() {
        return "/v1/models?output_modalities=text,embeddings,decisions";
    }

    /** {@code :batch} 变体只能走异步批处理接口。 */
    @Override
    public List<String> parseModelIds(JsonNode body) {
        return super.parseModelIds(body).stream().filter(id -> !id.endsWith(":batch")).toList();
    }
}
