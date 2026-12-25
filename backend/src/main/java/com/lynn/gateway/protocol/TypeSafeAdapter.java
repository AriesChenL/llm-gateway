package com.lynn.gateway.protocol;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.StreamDecoder;
import jakarta.servlet.http.HttpServletRequest;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * TypeSafe（Jev 决策模型，{@code https://api.typesafe.ai}）：只有决策接口，没有对话接口。
 * 请求与响应由 {@link com.lynn.gateway.protocol.endpoint.DirectDecisionAdapter} 直通，这里只管鉴权、模型列表与错误格式。
 */
@Component
public class TypeSafeAdapter implements ProtocolAdapter {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** 图片、长上下文等能力要靠这组请求头开启。 */
    private static final String OPT_IN_HEADER_PREFIX = "typesafe-danger-zone-";

    @Override
    public Protocol protocol() {
        return Protocol.TYPESAFE;
    }

    @Override
    public boolean supportsChat() {
        return false;
    }

    @Override
    public String path() {
        return "/v1/systemone";
    }

    @Override
    public String clientKey(HttpServletRequest request) {
        return ProtocolAdapter.bearerToken(request);
    }

    @Override
    public void applyUpstreamHeaders(HttpRequest.Builder upstream, String upstreamKey, HttpServletRequest client) {
        upstream.header("Authorization", "Bearer " + upstreamKey);
        if (client == null) return;
        for (String name : Collections.list(client.getHeaderNames())) {
            if (name.toLowerCase(Locale.ROOT).startsWith(OPT_IN_HEADER_PREFIX)) upstream.header(name, client.getHeader(name));
        }
    }

    /** 响应是 {@code {"models":[{"name":"jev-latest"}]}}，只列别名，具体版本号要手动填。 */
    @Override
    public List<String> parseModelIds(JsonNode body) {
        List<String> ids = new ArrayList<>();
        body.path("models").forEach(m -> ids.add(m.path("name").asString("")));
        return ids;
    }

    /** 错误体是 {@code {"detail": 文本 | 对象 | [{loc, msg}]}}。 */
    @Override
    public String extractErrorMessage(byte[] body) {
        String raw = ProtocolAdapter.super.extractErrorMessage(body);
        try {
            JsonNode detail = JSON.readTree(raw).path("detail");
            if (detail.isString()) return detail.asString();
            if (detail.path("message").isString()) return detail.get("message").asString();
            if (!detail.isMissingNode()) return detail.toString();
        } catch (JacksonException ignored) {
            // 非 JSON 错误体按原文返回
        }
        return raw;
    }

    @Override
    public String errorBody(String type, String message) {
        return AbstractOpenAiChatAdapter.openAiErrorBody(400, message);
    }

    @Override
    public ObjectNode probeBody(String upstreamModel) {
        throw chatUnsupported();
    }

    @Override
    public String conversationPrefix(ObjectNode body) {
        throw chatUnsupported();
    }

    @Override
    public void readUsage(JsonNode node, Usage usage) {
        throw chatUnsupported();
    }

    @Override
    public ObjectNode encodeRequest(CanonicalRequest request) {
        throw chatUnsupported();
    }

    @Override
    public CanonicalResponse decodeResponse(JsonNode body, String externalModel) {
        throw chatUnsupported();
    }

    @Override
    public StreamDecoder newStreamDecoder(String externalModel) {
        throw chatUnsupported();
    }

    private static GatewayException chatUnsupported() {
        return GatewayException.badRequest("Jev is a decision model, call /v1/decisions instead of a chat endpoint");
    }
}
