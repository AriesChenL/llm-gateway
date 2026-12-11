package com.lynn.gateway.relay.filter;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 读取并解析 JSON 请求体（有大小上限），取出 model 和 stream。 */
@Component
@Order(FilterOrder.PARSE)
public class RequestBodyFilter implements RelayFilter {
    /** base64 图片会膨胀约 1/3；30MB 足够一个请求带几张大图。 */
    public static final int MAX_BODY = 30 * 1024 * 1024;

    private final JsonMapper json;

    public RequestBodyFilter(JsonMapper json) {
        this.json = json;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        byte[] raw = ctx.request().getInputStream().readNBytes(MAX_BODY + 1);
        if (raw.length > MAX_BODY) {
            throw new GatewayException(413, "invalid_request_error", "request body exceeds " + MAX_BODY + " bytes");
        }
        JsonNode parsed;
        try {
            parsed = json.readTree(raw);
        } catch (JacksonException e) {
            parsed = null;
        }
        if (!(parsed instanceof ObjectNode body)) throw GatewayException.badRequest("body must be a JSON object");
        String model = body.path("model").asString("");
        if (model.isEmpty()) throw GatewayException.badRequest("model is required");
        ctx.parsed(body, model, body.path("stream").asBoolean(false));
        chain.next(ctx);
    }
}
