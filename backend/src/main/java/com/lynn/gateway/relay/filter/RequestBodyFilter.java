package com.lynn.gateway.relay.filter;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.relay.FilterOrder;
import com.lynn.gateway.relay.RelayChain;
import com.lynn.gateway.relay.RelayContext;
import com.lynn.gateway.relay.RelayFilter;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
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

    private static final int MAX_MODEL_NAME = 256;

    private final Semaphore memoryKb =
            new Semaphore((int) (Math.max(2L * MAX_BODY, Runtime.getRuntime().maxMemory() / 4) / 1024));
    private final JsonMapper json;

    public RequestBodyFilter(JsonMapper json) {
        this.json = json;
    }

    @Override
    public void apply(RelayContext ctx, RelayChain chain) throws IOException {
        reserveMemory(ctx);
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
        if (model.length() > MAX_MODEL_NAME || model.chars().anyMatch(Character::isISOControl)) {
            throw GatewayException.badRequest("model name is invalid");
        }
        switch (ctx.operation()) {
            case CHAT -> ctx.parsed(body, model, body.path("stream").asBoolean(false));
            case EMBEDDING -> {
                validateEmbeddingBody(body);
                ctx.parsed(body, model, false);
            }
            case DECISION -> {
                if (body.path("questions").isEmpty()) throw GatewayException.badRequest("questions must not be empty");
                ctx.parsed(body, model, false);
            }
        }
        chain.next(ctx);
    }

    /** 在途请求体合计不超过堆的四分之一：虚拟线程不限并发，不拦的话一批大图请求就能撑爆内存。 */
    private void reserveMemory(RelayContext ctx) {
        long declared = ctx.request().getContentLengthLong();
        int kb = Math.clamp(declared < 0 ? MAX_BODY : declared, 0, MAX_BODY) / 1024 + 1;
        if (!memoryKb.tryAcquire(kb)) {
            throw new GatewayException(503, "overloaded_error", "gateway is handling too much request data, retry shortly")
                    .retryAfter(Duration.ofSeconds(1));
        }
        ctx.onFinish(() -> memoryKb.release(kb));
    }

    private static void validateEmbeddingBody(ObjectNode body) {
        JsonNode input = body.get("input");
        if (input == null || input.isNull()) {
            throw GatewayException.badRequest("input is required");
        }
        if (input.isArray() && input.isEmpty()) {
            throw GatewayException.badRequest("input array must not be empty");
        }
        if (!input.isString() && !input.isArray()) {
            throw GatewayException.badRequest("input must be a string or non-empty array");
        }
        JsonNode fmt = body.get("encoding_format");
        if (fmt != null && !fmt.isNull()) {
            String v = fmt.asString("");
            if (!"float".equals(v) && !"base64".equals(v)) {
                throw GatewayException.badRequest("encoding_format must be 'float' or 'base64'");
            }
        }
    }
}
