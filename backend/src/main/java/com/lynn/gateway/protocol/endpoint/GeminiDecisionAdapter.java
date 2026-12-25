package com.lynn.gateway.protocol.endpoint;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ProtocolAdapter;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Gemini Decision 系列（{@code POST /v1beta/decisions}，https://ai.google.dev/gemini-api/docs/decisions-api）。
 * 答案结构与 Jev 一致，差别在请求：内容字段叫 {@code input} 且只收文本或内容块、说明与标准只收字符串、
 * 是非题的标准字段名不同、不认识的字段会报错；另外用量字段名不同。
 */
@Component
public class GeminiDecisionAdapter implements EndpointAdapter {

    @Override
    public RelayOperation operation() {
        return RelayOperation.DECISION;
    }

    @Override
    public Set<Protocol> supportedProtocols() {
        return Set.of(Protocol.GEMINI);
    }

    @Override
    public boolean isPassthrough() {
        return false;
    }

    @Override
    public String upstreamPath(ProtocolAdapter upstreamProtocol, String upstreamModel) {
        return "/v1beta/decisions";
    }

    @Override
    public ObjectNode buildRequest(ObjectNode ingressBody, String upstreamModel) {
        ObjectNode out = JsonNodeFactory.instance.objectNode().put("model", upstreamModel);
        if (ingressBody.has("state")) {
            out.set("input", input(ingressBody));
        } else if (ingressBody.has("input")) {
            // 音频、视频与 PDF 只有 Gemini 自己的写法能表达，原样带过去
            out.set("input", ingressBody.get("input"));
        } else {
            throw GatewayException.badRequest("state is required");
        }
        if (!(ingressBody.get("questions") instanceof ObjectNode questions)) {
            throw GatewayException.badRequest("questions must be an object keyed by question name");
        }
        ObjectNode target = out.putObject("questions");
        for (Map.Entry<String, JsonNode> e : questions.properties()) {
            target.set(e.getKey(), question(e.getKey(), e.getValue()));
        }
        return out;
    }

    private static JsonNode input(ObjectNode body) {
        String text = text(body.get("state"));
        JsonNode assets = body.path("assets");
        if (assets.isEmpty()) return JsonNodeFactory.instance.stringNode(text);
        ArrayNode blocks = JsonNodeFactory.instance.arrayNode();
        blocks.addObject().put("type", "text").put("text", text);
        for (Map.Entry<String, JsonNode> asset : assets.properties()) {
            String data = asset.getValue().path("data_base64").asString("");
            if (data.isEmpty()) throw GatewayException.badRequest("asset " + asset.getKey() + " has no data_base64");
            // 正文按名字引用图片，所以图片前标出它的名字
            blocks.addObject().put("type", "text").put("text", "\n" + asset.getKey() + ":\n");
            blocks.addObject().put("type", "image").put("data", data)
                    .put("mime_type", "png".equals(asset.getValue().path("format").asString("")) ? "image/png" : "image/jpeg");
        }
        return blocks;
    }

    private static ObjectNode question(String name, JsonNode source) {
        String type = source.path("type").asString("");
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("type", "predicate".equals(type) ? "noul" : type).put("instructions", text(source.path("instructions")));
        JsonNode criteria = source.path("criteria");
        switch (type) {
            case "noul", "predicate" -> {
                ObjectNode described = JsonNodeFactory.instance.objectNode();
                for (String side : new String[] {"true", "false"}) {
                    String text = text(criteria.path(criteria.has(side) ? side : side + "_description"));
                    if (!text.isEmpty()) described.put(side + "_description", text);
                }
                if (!described.isEmpty()) out.set("criteria", described);
            }
            case "choice" -> {
                ObjectNode options = out.putObject("criteria");
                criteria.properties().forEach(e -> options.put(e.getKey(), text(e.getValue())));
            }
            case "score" -> {
                ArrayNode levels = out.putArray("criteria");
                criteria.forEach(level -> levels.add(text(level)));
            }
            default -> throw GatewayException.badRequest(
                    "question " + name + ": type '" + type + "' is not supported by Gemini, use noul, choice or score");
        }
        return out;
    }

    /** 对象和数组按官方建议序列化成文本。 */
    private static String text(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return "";
        return node.isString() ? node.asString() : node.toString();
    }

    @Override
    public byte[] transformResponse(byte[] upstreamBody, ObjectNode ingressBody, String externalModel,
                                    Usage usage, JsonMapper json) throws IOException {
        JsonNode root;
        try {
            root = json.readTree(upstreamBody);
        } catch (JacksonException e) {
            throw new IOException("failed to parse Gemini decisions response", e);
        }
        usage.input = root.path("usage").path("total_input_tokens").asLong(0);
        usage.output = root.path("usage").path("total_output_tokens").asLong(0);

        ObjectNode out = JsonNodeFactory.instance.objectNode().put("model", externalModel);
        out.set("answers", root.path("answers"));
        out.putObject("usage").put("input_tokens", usage.input).put("output_tokens", usage.output);
        return json.writeValueAsBytes(out);
    }

    @Override
    public ObjectNode probeBody(String upstreamModel) {
        ObjectNode body = JsonNodeFactory.instance.objectNode().put("model", upstreamModel).put("input", "ping");
        body.putObject("questions").putObject("ok").put("type", "noul").put("instructions", "Is this text empty?");
        return body;
    }
}
