package com.lynn.gateway.protocol.endpoint;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ProtocolAdapter;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Google Gemini 原生向量跨协议适配器：
 * <ul>
 *   <li>将入口 OpenAI {@code POST /v1/embeddings} 自动转译为 Gemini {@code POST /v1beta/models/{model}:batchEmbedContents}</li>
 *   <li>支持单条文本或批量文本数组输入，自动映射 {@code dimensions} → {@code outputDimensionality}</li>
 *   <li>将 Gemini 响应统一转换回标准 OpenAI {@code object="list"} 格式，完整支持 {@code float} 与 {@code base64} 编码输出</li>
 * </ul>
 */
@Component
public class GeminiEmbeddingAdapter implements EndpointAdapter {
    private static final Set<Protocol> SUPPORTED = Set.of(Protocol.GEMINI);
    private static final String MODELS_PREFIX = "models/";

    @Override
    public RelayOperation operation() {
        return RelayOperation.EMBEDDING;
    }

    @Override
    public Set<Protocol> supportedProtocols() {
        return SUPPORTED;
    }

    @Override
    public boolean isPassthrough() {
        return false;
    }

    @Override
    public String upstreamPath(ProtocolAdapter upstreamProtocol, String upstreamModel) {
        String cleanModel = stripModelsPrefix(upstreamModel);
        String encoded = URLEncoder.encode(cleanModel, StandardCharsets.UTF_8).replace("+", "%20");
        return "/v1beta/models/" + encoded + ":batchEmbedContents";
    }

    @Override
    public ObjectNode buildRequest(ObjectNode ingressBody, String upstreamModel) {
        List<String> texts = extractTexts(ingressBody.get("input"));
        String fullModel = MODELS_PREFIX + stripModelsPrefix(upstreamModel);
        Integer dimensions = ingressBody.path("dimensions").isIntegralNumber()
                ? ingressBody.get("dimensions").asInt()
                : null;

        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ArrayNode requests = root.putArray("requests");
        for (String text : texts) {
            ObjectNode req = requests.addObject();
            req.put("model", fullModel);
            req.putObject("content").putArray("parts").addObject().put("text", text);
            if (dimensions != null && dimensions > 0) {
                req.put("outputDimensionality", dimensions);
            }
        }
        return root;
    }

    @Override
    public byte[] transformResponse(byte[] upstreamBody, ObjectNode ingressBody, String externalModel,
                                    Usage usage, JsonMapper json) throws IOException {
        JsonNode root;
        try {
            root = json.readTree(upstreamBody);
        } catch (JacksonException e) {
            throw new IOException("failed to parse Gemini embeddings response", e);
        }

        boolean asBase64 = "base64".equalsIgnoreCase(ingressBody.path("encoding_format").asString("float"));
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("object", "list");
        ArrayNode data = out.putArray("data");

        JsonNode embeddings = root.path("embeddings");
        long totalTokens = 0;
        if (embeddings.isArray()) {
            int idx = 0;
            for (JsonNode item : embeddings) {
                JsonNode values = item.path("values");
                ObjectNode entry = data.addObject();
                entry.put("object", "embedding");
                entry.put("index", idx++);
                if (asBase64) {
                    entry.put("embedding", encodeFloatArrayBase64(values));
                } else {
                    entry.set("embedding", values.isArray() ? values : JsonNodeFactory.instance.arrayNode());
                }
                long itemTokens = item.path("statistics").path("tokenCount").asLong(0);
                if (itemTokens > 0) totalTokens += itemTokens;
            }
        } else if (root.path("embedding").path("values").isArray()) {
            JsonNode values = root.path("embedding").path("values");
            ObjectNode entry = data.addObject();
            entry.put("object", "embedding");
            entry.put("index", 0);
            if (asBase64) {
                entry.put("embedding", encodeFloatArrayBase64(values));
            } else {
                entry.set("embedding", values);
            }
        }

        if (totalTokens == 0 && root.path("usageMetadata").path("promptTokenCount").isNumber()) {
            totalTokens = Math.max(0, root.path("usageMetadata").path("promptTokenCount").asLong(0));
        }

        usage.input = Math.max(0, totalTokens);
        usage.output = 0;
        usage.cacheRead = 0;
        usage.cacheWrite = 0;

        out.put("model", externalModel);
        ObjectNode usageNode = out.putObject("usage");
        usageNode.put("prompt_tokens", usage.input);
        usageNode.put("total_tokens", usage.input);
        return json.writeValueAsBytes(out);
    }

    @Override
    public ObjectNode probeBody(String upstreamModel) {
        ObjectNode req = JsonNodeFactory.instance.objectNode();
        req.put("model", upstreamModel);
        req.put("input", "ping");
        return buildRequest(req, upstreamModel);
    }

    private static List<String> extractTexts(JsonNode input) {
        if (input == null || input.isNull()) {
            throw GatewayException.badRequest("input is required");
        }
        if (input.isString()) {
            return List.of(input.asString(""));
        }
        if (input.isArray() && !input.isEmpty()) {
            List<String> texts = new ArrayList<>(input.size());
            for (JsonNode item : input) {
                if (!item.isString()) {
                    throw GatewayException.badRequest("Gemini embeddings only support string or string[] input");
                }
                texts.add(item.asString(""));
            }
            return texts;
        }
        throw GatewayException.badRequest("input must be a non-empty string or array of strings");
    }

    /** 按 OpenAI SDK 规范将 float32 向量编码为 Little-Endian IEEE 754 Base64 字符串。 */
    static String encodeFloatArrayBase64(JsonNode values) {
        if (values == null || !values.isArray() || values.isEmpty()) return "";
        ByteBuffer buf = ByteBuffer.allocate(values.size() * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (JsonNode n : values) {
            buf.putFloat((float) n.asDouble(0.0));
        }
        return Base64.getEncoder().encodeToString(buf.array());
    }

    private static String stripModelsPrefix(String model) {
        if (model == null) return "";
        return model.startsWith(MODELS_PREFIX) ? model.substring(MODELS_PREFIX.length()) : model;
    }
}
