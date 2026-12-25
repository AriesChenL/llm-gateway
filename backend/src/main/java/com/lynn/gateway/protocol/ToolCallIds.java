package com.lynn.gateway.protocol;

import com.lynn.gateway.common.Hashing;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 工具调用 id 的跨协议处理。Gemini 3 要求下一轮原样带回 {@code thoughtSignature}，其他协议没有放它的位置，
 * 但所有客户端都会原样回传工具调用 id，所以把签名编码在 id 末尾，发往其他上游时再去掉。
 */
public final class ToolCallIds {
    private static final String SIGNATURE_MARK = "__sig_";
    /** OpenAI Responses 的 call_id 上限。 */
    private static final int MAX_LENGTH = 64;
    private static final Set<String> ID_FIELDS = Set.of("id", "tool_call_id", "tool_use_id", "call_id");

    private ToolCallIds() {}

    public static String withSignature(String id, String signature) {
        if (signature == null || signature.isEmpty()) return id;
        return id + SIGNATURE_MARK + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(signature.getBytes(StandardCharsets.UTF_8));
    }

    /** id 里携带的签名；没有则返回 null。 */
    public static String signatureOf(String id) {
        int at = id == null ? -1 : id.indexOf(SIGNATURE_MARK);
        if (at < 0) return null;
        try {
            return new String(Base64.getUrlDecoder().decode(id.substring(at + SIGNATURE_MARK.length())), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 发往上游前去掉签名；超长或含特殊字符的 id 换成确定性的短 id，调用与结果两侧得到相同的值。 */
    public static String forUpstream(String id) {
        if (id == null || id.isEmpty()) return "";
        int at = id.indexOf(SIGNATURE_MARK);
        String plain = at < 0 ? id : id.substring(0, at);
        boolean valid = !plain.isEmpty() && plain.length() <= MAX_LENGTH
                && plain.chars().allMatch(c -> c == '_' || c == '-' || (c < 128 && Character.isLetterOrDigit(c)));
        return valid ? plain : "call_" + Hashing.sha256Hex(id).substring(0, 24);
    }

    /** 同协议直通时，清掉历史消息里由网关附加的签名；没有就原样返回，不拷贝。 */
    static JsonNode stripSignatures(JsonNode node) {
        if (!containsSignature(node)) return node;
        if (node.isObject()) {
            ObjectNode out = JsonNodeFactory.instance.objectNode();
            for (var e : node.properties()) {
                JsonNode v = e.getValue();
                out.set(e.getKey(), isSignedId(e.getKey(), v)
                        ? JsonNodeFactory.instance.stringNode(forUpstream(v.asString())) : stripSignatures(v));
            }
            return out;
        }
        ArrayNode out = JsonNodeFactory.instance.arrayNode();
        for (JsonNode child : node) out.add(stripSignatures(child));
        return out;
    }

    private static boolean containsSignature(JsonNode node) {
        if (node.isObject()) {
            for (var e : node.properties()) {
                if (isSignedId(e.getKey(), e.getValue()) || containsSignature(e.getValue())) return true;
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                if (containsSignature(child)) return true;
            }
        }
        return false;
    }

    private static boolean isSignedId(String key, JsonNode value) {
        return ID_FIELDS.contains(key) && value.isString() && value.asString().contains(SIGNATURE_MARK);
    }
}
