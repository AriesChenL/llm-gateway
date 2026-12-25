package com.lynn.gateway.protocol.endpoint;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ProtocolAdapter;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 对话以外、一问一答式接口（向量、决策）的上游适配策略：一个实现负责一种 {@link RelayOperation} 在若干渠道协议上的
 * 路径、请求体与响应体。接入新厂商只需新增一个实现类注册为 Spring Bean。
 */
public interface EndpointAdapter {

    RelayOperation operation();

    /** 本适配器支持的上游渠道协议集合。 */
    Set<Protocol> supportedProtocols();

    /** 计算发往上游的相对请求路径（经 {@code UpstreamUrls.resolveUri} 拼接基础地址）。 */
    String upstreamPath(ProtocolAdapter upstreamProtocol, String upstreamModel);

    /** 根据入口请求体构造发往上游的 JSON 请求体。 */
    ObjectNode buildRequest(ObjectNode ingressBody, String upstreamModel);

    /** 读取上游响应用量，并按需转换为入口格式；格式一致的实现直接返回原字节，避免大数组拷贝。 */
    byte[] transformResponse(byte[] upstreamBody, ObjectNode ingressBody, String externalModel,
                             Usage usage, JsonMapper json) throws IOException;

    /** 后台「测试渠道」使用的最小请求体。 */
    ObjectNode probeBody(String upstreamModel);

    /** 响应是否原样转发（决定是否保留上游的 content-type）。 */
    default boolean isPassthrough() {
        return true;
    }

    /** 浅拷贝请求体并换成上游模型名，不改动入参。 */
    static ObjectNode copyWithModel(ObjectNode ingressBody, String upstreamModel) {
        ObjectNode copy = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> e : ingressBody.properties()) {
            copy.set(e.getKey(), e.getValue());
        }
        copy.put("model", upstreamModel);
        return copy;
    }
}
