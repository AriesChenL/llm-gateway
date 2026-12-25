package com.lynn.gateway.protocol.endpoint;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ProtocolAdapter;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 智谱 GLM BigModel v4 原生向量适配器（默认 Base URL {@code https://open.bigmodel.cn/api/paas/v4}）：
 * 直接请求 {@code POST /embeddings}（不拼多余 {@code /v1}），兼容 {@code embedding-3} / {@code embedding-2} 与 {@code dimensions}。
 */
@Component
public class GlmEmbeddingAdapter implements EndpointAdapter {
    private static final Set<Protocol> SUPPORTED = Set.of(Protocol.GLM);

    @Override
    public RelayOperation operation() {
        return RelayOperation.EMBEDDING;
    }

    @Override
    public Set<Protocol> supportedProtocols() {
        return SUPPORTED;
    }

    @Override
    public String upstreamPath(ProtocolAdapter upstreamProtocol, String upstreamModel) {
        return "/embeddings";
    }

    @Override
    public ObjectNode buildRequest(ObjectNode ingressBody, String upstreamModel) {
        return EndpointAdapter.copyWithModel(ingressBody, upstreamModel);
    }

    @Override
    public byte[] transformResponse(byte[] upstreamBody, ObjectNode ingressBody, String externalModel,
                                    Usage usage, JsonMapper json) {
        OpenAiEmbeddingAdapter.readOpenAiEmbeddingUsage(upstreamBody, usage, json);
        return upstreamBody;
    }

    @Override
    public ObjectNode probeBody(String upstreamModel) {
        return JsonNodeFactory.instance.objectNode()
                .put("model", upstreamModel)
                .put("input", "ping");
    }
}
