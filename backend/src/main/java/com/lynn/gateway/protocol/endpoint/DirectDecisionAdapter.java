package com.lynn.gateway.protocol.endpoint;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ProtocolAdapter;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 决策接口的直通适配：TypeSafe Jev 走 {@code /v1/systemone}，OpenRouter、OpenAI 与兼容中转走 {@code /v1/decisions}，
 * 请求与响应都不改写，各家新增的问题类型与字段不需要网关跟进。
 */
@Component
public class DirectDecisionAdapter implements EndpointAdapter {

    @Override
    public RelayOperation operation() {
        return RelayOperation.DECISION;
    }

    @Override
    public Set<Protocol> supportedProtocols() {
        return Set.of(Protocol.TYPESAFE, Protocol.OPENROUTER, Protocol.OPENAI, Protocol.OPENAI_RESPONSES);
    }

    @Override
    public String upstreamPath(ProtocolAdapter upstreamProtocol, String upstreamModel) {
        return upstreamProtocol.protocol() == Protocol.TYPESAFE ? "/v1/systemone" : "/v1/decisions";
    }

    @Override
    public ObjectNode buildRequest(ObjectNode ingressBody, String upstreamModel) {
        return EndpointAdapter.copyWithModel(ingressBody, upstreamModel);
    }

    @Override
    public byte[] transformResponse(byte[] upstreamBody, ObjectNode ingressBody, String externalModel,
                                    Usage usage, JsonMapper json) {
        try {
            JsonNode u = json.readTree(upstreamBody).path("usage");
            usage.cacheRead = u.path("input_tokens_details").path("cached_tokens").asLong(0);
            usage.input = Math.max(0, u.path("input_tokens").asLong(0) - usage.cacheRead);
            usage.output = u.path("output_tokens").asLong(0);
        } catch (JacksonException ignored) {
            // 记账解析失败不影响已成功返回的结果
        }
        return upstreamBody;
    }

    @Override
    public ObjectNode probeBody(String upstreamModel) {
        ObjectNode body = JsonNodeFactory.instance.objectNode().put("model", upstreamModel).put("state", "ping");
        body.putObject("questions").putObject("ok").put("type", "noul").put("instructions", "Is this text empty?");
        return body;
    }
}
