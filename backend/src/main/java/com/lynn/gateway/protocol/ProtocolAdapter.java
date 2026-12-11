package com.lynn.gateway.protocol;

import com.lynn.gateway.domain.Usage;
import jakarta.servlet.http.HttpServletRequest;
import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 不同协议之间所有有差异的地方都收在这里（策略模式）。请求原样透传、不做格式转换，
 * 所以某种协议的请求只会路由到 {@link #id()} 相同的渠道。
 * 支持新协议：新增一个实现本接口的 Spring 组件，再给它的路径加一个转发入口。
 */
public interface ProtocolAdapter {

    /** 对应 {@code channels.protocol} 列的取值。 */
    String id();

    /** 请求路径，网关和上游一致（拼在渠道 base URL 后面）。 */
    String path();

    /** 调用方带的网关 API Key，没有则返回 null。 */
    String clientKey(HttpServletRequest request);

    /** 发往上游前调整请求体，比如要求流式响应返回用量。每个请求只调用一次。 */
    default void prepare(ObjectNode body, boolean stream) {}

    /** 后台「测试渠道」用的最小请求体：一句话、尽量少的输出。 */
    ObjectNode probeBody(String upstreamModel);

    /** 设置上游鉴权头，以及需要从调用方透传的请求头；{@code client} 为 null 表示后台发起的测试请求。 */
    void applyUpstreamHeaders(HttpRequest.Builder upstream, String upstreamKey, HttpServletRequest client);

    /**
     * 请求里能从第一轮起就标识一个会话的部分。前缀相同的请求会被路由到同一个渠道，
     * 这样上游的 prompt cache 才能命中。
     */
    String conversationPrefix(ObjectNode body);

    /** 从完整响应或一个流式事件里读取用量写入 {@code usage}；没有用量的节点直接忽略。 */
    void readUsage(JsonNode node, Usage usage);

    /** 上游「列出可用模型」的路径；OpenAI 和 Anthropic 都是 GET /v1/models。 */
    default String modelsPath() {
        return "/v1/models";
    }

    /** 从「列出可用模型」的响应里取模型名；两家都是 {"data":[{"id":"..."}]}。 */
    default List<String> parseModelIds(JsonNode body) {
        List<String> ids = new ArrayList<>();
        for (JsonNode m : body.path("data")) {
            String id = m.path("id").asString("");
            if (!id.isEmpty()) ids.add(id);
        }
        return ids;
    }

    /** 按本协议格式生成的错误响应体。 */
    String errorBody(String type, String message);

    static String bearerToken(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        return auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7).trim() : null;
    }
}
