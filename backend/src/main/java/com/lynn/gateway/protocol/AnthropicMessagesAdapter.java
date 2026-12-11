package com.lynn.gateway.protocol;

import com.lynn.gateway.domain.Usage;
import jakarta.servlet.http.HttpServletRequest;
import java.net.http.HttpRequest;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Anthropic Messages 协议。 */
@Component
public class AnthropicMessagesAdapter implements ProtocolAdapter {
    private static final String DEFAULT_VERSION = "2023-06-01";

    @Override
    public String id() {
        return "anthropic";
    }

    @Override
    public String path() {
        return "/v1/messages";
    }

    @Override
    public String clientKey(HttpServletRequest request) {
        String key = request.getHeader("x-api-key");
        return key != null ? key : ProtocolAdapter.bearerToken(request);
    }

    @Override
    public ObjectNode probeBody(String upstreamModel) {
        ObjectNode body = JsonNodeFactory.instance.objectNode().put("model", upstreamModel).put("max_tokens", 1);
        body.putArray("messages").addObject().put("role", "user").put("content", "ping");
        return body;
    }

    @Override
    public void applyUpstreamHeaders(HttpRequest.Builder upstream, String upstreamKey, HttpServletRequest client) {
        upstream.header("x-api-key", upstreamKey);
        String version = client == null ? null : client.getHeader("anthropic-version");
        upstream.header("anthropic-version", version != null ? version : DEFAULT_VERSION);
        String beta = client == null ? null : client.getHeader("anthropic-beta");
        if (beta != null) upstream.header("anthropic-beta", beta);
    }

    @Override
    public String conversationPrefix(ObjectNode body) {
        return body.path("system").toString() + body.path("messages").path(0).toString();
    }

    /**
     * input_tokens 不含缓存 token。流式响应在 message_start 里给一次用量，在 message_delta 里再给累计值，
     * 所以出现的字段直接覆盖之前的值。
     */
    @Override
    public void readUsage(JsonNode node, Usage usage) {
        JsonNode u = node.has("message") ? node.path("message").path("usage") : node.path("usage");
        if (!u.isObject()) return;
        if (u.path("input_tokens").isNumber()) usage.input = u.get("input_tokens").asLong();
        if (u.path("output_tokens").isNumber()) usage.output = u.get("output_tokens").asLong();
        if (u.path("cache_read_input_tokens").isNumber()) usage.cacheRead = u.get("cache_read_input_tokens").asLong();
        if (u.path("cache_creation_input_tokens").isNumber()) usage.cacheWrite = u.get("cache_creation_input_tokens").asLong();
    }

    @Override
    public String errorBody(String type, String message) {
        ObjectNode root = JsonNodeFactory.instance.objectNode().put("type", "error");
        root.putObject("error").put("type", type).put("message", message);
        return root.toString();
    }
}
