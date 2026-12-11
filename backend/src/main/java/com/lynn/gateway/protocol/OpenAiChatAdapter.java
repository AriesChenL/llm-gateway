package com.lynn.gateway.protocol;

import com.lynn.gateway.domain.Usage;
import jakarta.servlet.http.HttpServletRequest;
import java.net.http.HttpRequest;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** OpenAI Chat Completions 协议。 */
@Component
public class OpenAiChatAdapter implements ProtocolAdapter {

    @Override
    public String id() {
        return "openai";
    }

    @Override
    public String path() {
        return "/v1/chat/completions";
    }

    @Override
    public String clientKey(HttpServletRequest request) {
        return ProtocolAdapter.bearerToken(request);
    }

    /** 流式响应只有显式要求才返回用量；没有用量就既没法计费也没法记录 token。 */
    @Override
    public void prepare(ObjectNode body, boolean stream) {
        if (!stream) return;
        ObjectNode opts = body.path("stream_options").isObject()
                ? (ObjectNode) body.get("stream_options") : body.putObject("stream_options");
        opts.put("include_usage", true);
    }

    /** 不带 max_tokens：新模型只认 max_completion_tokens，兼容接口又不一定认它，回复一句话的开销可以忽略。 */
    @Override
    public ObjectNode probeBody(String upstreamModel) {
        ObjectNode body = JsonNodeFactory.instance.objectNode().put("model", upstreamModel);
        body.putArray("messages").addObject().put("role", "user").put("content", "ping");
        return body;
    }

    @Override
    public void applyUpstreamHeaders(HttpRequest.Builder upstream, String upstreamKey, HttpServletRequest client) {
        upstream.header("Authorization", "Bearer " + upstreamKey);
    }

    /** 开头的 system/developer 消息加上第一条其他消息：从第一轮起就保持不变。 */
    @Override
    public String conversationPrefix(ObjectNode body) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode m : body.path("messages")) {
            sb.append(m);
            String role = m.path("role").asString("");
            if (!role.equals("system") && !role.equals("developer")) break;
        }
        return sb.toString();
    }

    /** prompt_tokens 包含缓存 token，减掉之后才是未命中缓存的输入。 */
    @Override
    public void readUsage(JsonNode node, Usage usage) {
        JsonNode u = node.path("usage");
        if (!u.isObject()) return;
        JsonNode details = u.path("prompt_tokens_details");
        usage.cacheRead = details.path("cached_tokens").asLong(0);
        usage.cacheWrite = details.path("cache_write_tokens").asLong(0);
        // 简化处理：假设 prompt_tokens 也包含 cache_write_tokens（OpenAI 文档没写明），需要拿真实账单核对
        usage.input = Math.max(0, u.path("prompt_tokens").asLong(0) - usage.cacheRead - usage.cacheWrite);
        usage.output = u.path("completion_tokens").asLong(0);
    }

    @Override
    public String errorBody(String type, String message) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.putObject("error").put("type", type).put("message", message);
        return root.toString();
    }
}
