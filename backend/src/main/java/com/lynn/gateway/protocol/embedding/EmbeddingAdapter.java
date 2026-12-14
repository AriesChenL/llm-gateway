package com.lynn.gateway.protocol.embedding;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ProtocolAdapter;
import java.io.IOException;
import java.util.Set;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 上游文本向量化（Embeddings）协议适配策略接口：
 * <ul>
 *   <li>对外统一暴露标准 OpenAI {@code POST /v1/embeddings} 入口；</li>
 *   <li>对 OpenAI / 兼容中转 / GLM 等上游走零损耗直通，对 Gemini 原生端点自动双向转译为 OpenAI 响应格式；</li>
 *   <li>后续接入 Cohere / Voyage / Jina 等专用向量厂商只需新增一个实现类注册为 Spring Bean。</li>
 * </ul>
 */
public interface EmbeddingAdapter {

    /** 本适配器支持的上游渠道协议集合。 */
    Set<Protocol> supportedProtocols();

    /** 计算发往上游的相对请求路径（经 {@code UpstreamUrls.resolveUri} 拼接基础地址）。 */
    String upstreamPath(ProtocolAdapter upstreamProtocol, String upstreamModel);

    /** 根据入口 OpenAI Embedding 请求体构造发往上游的 JSON 请求体。 */
    ObjectNode buildRequest(ObjectNode ingressBody, String upstreamModel);

    /**
     * 解析上游向量响应用量并按需转换为标准 OpenAI Embeddings JSON 响应字节。
     * 同协议直通实现直接返回原字节以保证大向量数组零拷贝开销。
     */
    byte[] transformResponse(byte[] upstreamBody, ObjectNode ingressBody, String externalModel,
                             Usage usage, JsonMapper json) throws IOException;

    /** 后台「测试渠道」使用的极简向量探测请求体。 */
    ObjectNode probeBody(String upstreamModel);

    /** 是否为同协议直通（错误体透传策略与对话直通保持一致）。 */
    default boolean isPassthrough() {
        return true;
    }
}
