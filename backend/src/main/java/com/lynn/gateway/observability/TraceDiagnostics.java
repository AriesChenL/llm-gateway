package com.lynn.gateway.observability;

import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.ContentPart;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 提取发往上游请求的 Prompt Cache 诊断指纹与脱敏请求快照：
 * <ul>
 *   <li>{@code systemHash}：规范化后的 system / instructions 文本 12 位 SHA-256 指纹</li>
 *   <li>{@code prefixHash}：稳定会话前缀（tools + system + 首条非 system 消息，剥离 {@code cache_control}）的 12 位 SHA-256 指纹</li>
 *   <li>{@code messageCount}：发往上游的消息总条数（含 system / instructions）</li>
 *   <li>{@code requestPreview}：剔除 base64 图片内联数据并按字符上限截断后的上游请求 JSON</li>
 * </ul>
 */
@Component
@EnableConfigurationProperties(TraceProperties.class)
public class TraceDiagnostics {
    private static final Logger log = LoggerFactory.getLogger(TraceDiagnostics.class);
    private static final int HASH_HEX_LENGTH = 12;
    private static final int BASE64_DATA_REDACT_MIN_LEN = 64;
    private static final int INLINE_MEDIA_REDACT_MIN_LEN = 128;
    private static final int MAX_EMBEDDING_PREVIEW_ITEMS = 8;
    private static final int MAX_EMBEDDING_PREVIEW_ITEM_CHARS = 1024;

    private final TraceProperties properties;
    private final JsonMapper json;

    public TraceDiagnostics(TraceProperties properties, JsonMapper json) {
        this.properties = properties == null ? TraceProperties.defaults() : properties;
        this.json = json;
    }

    /** 从同协议直通或入口请求 JSON 采集前缀指纹与脱敏快照（绝不修改传入的 {@code body}）。 */
    public TracePrefixSnapshot captureBody(ProtocolAdapter adapter, ObjectNode body) {
        if (body == null) return TracePrefixSnapshot.EMPTY;
        Protocol protocol = adapter == null ? Protocol.OPENAI : adapter.protocol();
        return extractFromBody(protocol, body);
    }

    /**
     * 为 Embeddings 向量请求采集输入条数与轻量截断快照（不计算对话 Prompt Cache 前缀哈希）。
     * 针对大批量 RAG 文档输入先裁剪条目数与单条长度再序列化，避免大对象拷贝与 GC 压力。
     */
    public TracePrefixSnapshot captureEmbeddingBody(ObjectNode body) {
        if (body == null) return TracePrefixSnapshot.EMPTY;
        Integer itemCount = null;
        JsonNode input = body.get("input");
        if (input != null && !input.isNull()) {
            if (input.isString()) {
                itemCount = 1;
            } else if (input.isArray()) {
                // 区分单条 token ID 数组（如 [101, 204]）与批量字符串/二维数组
                boolean allNumbers = !input.isEmpty();
                for (JsonNode child : input) {
                    if (!child.isNumber()) {
                        allNumbers = false;
                        break;
                    }
                }
                itemCount = allNumbers ? 1 : input.size();
            }
        }
        String preview = properties.storeRequestPreview() ? buildEmbeddingPreview(body) : null;
        return new TracePrefixSnapshot(null, null, itemCount, preview);
    }

    private String buildEmbeddingPreview(ObjectNode body) {
        ObjectNode compact = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> e : body.properties()) {
            String key = e.getKey();
            JsonNode val = e.getValue();
            if ("input".equals(key)) {
                compact.set(key, compactEmbeddingInput(val));
            } else {
                compact.set(key, sanitizeForPreview(val));
            }
        }
        return buildPreview(compact);
    }

    private static JsonNode compactEmbeddingInput(JsonNode input) {
        if (input == null || input.isNull()) return JsonNodeFactory.instance.nullNode();
        if (input.isString()) {
            return JsonNodeFactory.instance.stringNode(truncateEmbeddingItem(input.asString("")));
        }
        if (input.isArray()) {
            ArrayNode out = JsonNodeFactory.instance.arrayNode();
            int limit = Math.min(input.size(), MAX_EMBEDDING_PREVIEW_ITEMS);
            for (int i = 0; i < limit; i++) {
                JsonNode item = input.get(i);
                if (item.isString()) {
                    out.add(truncateEmbeddingItem(item.asString("")));
                } else if (item.isArray() && item.size() > 32) {
                    out.add("<token array: " + item.size() + " items>");
                } else {
                    out.add(item);
                }
            }
            if (input.size() > limit) {
                out.add("... (+" + (input.size() - limit) + " more items)");
            }
            return out;
        }
        return input;
    }

    private static String truncateEmbeddingItem(String text) {
        if (text.length() <= MAX_EMBEDDING_PREVIEW_ITEM_CHARS) return text;
        int cut = MAX_EMBEDDING_PREVIEW_ITEM_CHARS;
        if (Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
        return text.substring(0, cut) + "... [" + text.length() + " chars]";
    }

    /**
     * 从跨协议 SDK 路径发往上游的 {@link CanonicalRequest} 采集前缀指纹与脱敏快照。
     * 优先通过目标渠道的 {@link ProtocolAdapter#encodeRequest(CanonicalRequest)} 生成协议原生 JSON，
     * 保证与直通路径的哈希算法、消息计数与预览格式完全一致。
     */
    public TracePrefixSnapshot captureUpstream(ProtocolAdapter upstreamAdapter, CanonicalRequest upstreamRequest) {
        if (upstreamRequest == null) return TracePrefixSnapshot.EMPTY;
        if (upstreamAdapter != null) {
            try {
                ObjectNode encoded = upstreamAdapter.encodeRequest(upstreamRequest);
                if (encoded != null) {
                    return extractFromBody(upstreamAdapter.protocol(), encoded);
                }
            } catch (RuntimeException e) {
                log.debug("failed to encode upstream request preview for {}: {}", upstreamAdapter.id(), e.getMessage());
            }
        }
        return extractFromCanonical(upstreamRequest);
    }

    private TracePrefixSnapshot extractFromBody(Protocol protocol, ObjectNode body) {
        ExtractedPrefix extracted = switch (protocol) {
            case OPENAI_RESPONSES -> extractResponses(body);
            case ANTHROPIC -> extractAnthropic(body);
            case GEMINI -> extractGemini(body);
            case OPENAI, DEEPSEEK, GLM -> extractOpenAiChat(body);
        };

        JsonNode tools = body.get("tools");
        String toolsCanonical = (tools != null && tools.isArray() && !tools.isEmpty())
                ? json.writeValueAsString(normalizeForHash(tools))
                : "";

        String systemHash = extracted.systemCanonical().isEmpty()
                ? null
                : shortSha256(extracted.systemCanonical());

        String prefixHash = buildPrefixHash(toolsCanonical, extracted.systemCanonical(), extracted.firstMessage());
        String preview = properties.storeRequestPreview() ? buildPreview(body) : null;

        return new TracePrefixSnapshot(systemHash, prefixHash, extracted.messageCount(), preview);
    }

    private TracePrefixSnapshot extractFromCanonical(CanonicalRequest req) {
        String systemCanonical = req.joinedSystemText();
        String systemHash = systemCanonical.isEmpty() ? null : shortSha256(systemCanonical);

        ObjectNode firstNode = null;
        if (!req.messages().isEmpty()) {
            CanonicalMessage first = req.messages().getFirst();
            firstNode = JsonNodeFactory.instance.objectNode();
            firstNode.put("role", first.role().name().toLowerCase());
            ArrayNode parts = firstNode.putArray("parts");
            for (ContentPart part : first.parts()) {
                parts.add(part.toString());
            }
        }
        String toolsCanonical = req.tools().isEmpty() ? "" : req.tools().toString();
        String prefixHash = buildPrefixHash(toolsCanonical, systemCanonical, firstNode);
        int msgCount = req.systemMessages().size() + req.messages().size();
        return new TracePrefixSnapshot(systemHash, prefixHash, msgCount, null);
    }

    private ExtractedPrefix extractOpenAiChat(ObjectNode body) {
        JsonNode messages = body.get("messages");
        if (messages == null || !messages.isArray()) {
            return new ExtractedPrefix("", null, null);
        }
        List<String> systemParts = new ArrayList<>();
        JsonNode firstNonSystem = null;
        boolean inLeadingSystem = true;
        for (JsonNode m : messages) {
            String role = m.path("role").asString("");
            boolean isSystem = "system".equals(role) || "developer".equals(role);
            if (inLeadingSystem && isSystem) {
                String text = extractContentCanonical(m.get("content"));
                if (!text.isEmpty()) systemParts.add(text);
            } else {
                inLeadingSystem = false;
                if (firstNonSystem == null) {
                    firstNonSystem = m;
                }
            }
        }
        return new ExtractedPrefix(String.join("\n\n", systemParts), firstNonSystem, messages.size());
    }

    private ExtractedPrefix extractResponses(ObjectNode body) {
        List<String> systemParts = new ArrayList<>();
        int count = 0;

        JsonNode instructions = body.get("instructions");
        if (instructions != null && !instructions.isNull()) {
            String text = extractContentCanonical(instructions);
            if (!text.isEmpty()) {
                systemParts.add(text);
                count++;
            }
        }

        JsonNode firstNonSystem = null;
        JsonNode input = body.get("input");
        if (input != null && !input.isNull()) {
            if (input.isString()) {
                String val = input.asString("");
                if (!val.isEmpty()) {
                    count++;
                    firstNonSystem = input;
                }
            } else if (input.isArray()) {
                count += input.size();
                boolean inLeadingSystem = true;
                for (JsonNode item : input) {
                    String type = item.path("type").asString("");
                    String role = item.path("role").asString("");
                    boolean isSystem = (type.isEmpty() || "message".equals(type))
                            && ("system".equals(role) || "developer".equals(role));
                    if (inLeadingSystem && isSystem) {
                        String text = extractContentCanonical(item.get("content"));
                        if (!text.isEmpty()) systemParts.add(text);
                    } else {
                        inLeadingSystem = false;
                        if (firstNonSystem == null) {
                            firstNonSystem = item;
                        }
                    }
                }
            } else {
                count++;
                firstNonSystem = input;
            }
        }
        return new ExtractedPrefix(String.join("\n\n", systemParts), firstNonSystem, count == 0 ? null : count);
    }

    private ExtractedPrefix extractAnthropic(ObjectNode body) {
        return extractSystemAndList(body.get("system"), body.get("messages"));
    }

    private ExtractedPrefix extractGemini(ObjectNode body) {
        JsonNode sysInstr = body.has("systemInstruction") ? body.get("systemInstruction") : body.get("system_instruction");
        JsonNode sysContent = (sysInstr != null && !sysInstr.isNull() && sysInstr.has("parts"))
                ? sysInstr.get("parts") : sysInstr;
        return extractSystemAndList(sysContent, body.get("contents"));
    }

    private ExtractedPrefix extractSystemAndList(JsonNode systemNode, JsonNode listNode) {
        String systemCanonical = "";
        int count = 0;
        if (systemNode != null && !systemNode.isNull()) {
            String text = extractContentCanonical(systemNode);
            if (!text.isEmpty()) {
                systemCanonical = text;
                count++;
            }
        }
        JsonNode firstNonSystem = null;
        if (listNode != null && listNode.isArray()) {
            count += listNode.size();
            if (!listNode.isEmpty()) {
                firstNonSystem = listNode.get(0);
            }
        }
        return new ExtractedPrefix(systemCanonical, firstNonSystem, count == 0 ? null : count);
    }

    /**
     * 将纯文本或文本块数组提取为统一文本（忽略 Anthropic {@code cache_control} 等易变字段）；
     * 若含非文本块则退回规范化 JSON，保证多模态内容改动也能被检测到。
     */
    private String extractContentCanonical(JsonNode node) {
        if (node == null || node.isNull()) return "";
        if (node.isString()) return node.asString("");
        if (node.isArray()) {
            List<String> texts = new ArrayList<>();
            boolean allText = true;
            for (JsonNode item : node) {
                if (item.isString()) {
                    String t = item.asString("");
                    if (!t.isEmpty()) texts.add(t);
                } else if (item.isObject() && isPureTextBlock(item)) {
                    String t = item.path("text").asString("");
                    if (!t.isEmpty()) texts.add(t);
                } else {
                    allText = false;
                    break;
                }
            }
            if (allText) return String.join("\n\n", texts);
        }
        return json.writeValueAsString(normalizeForHash(node));
    }

    private static boolean isPureTextBlock(JsonNode item) {
        if (!item.has("text") || !item.get("text").isString()) return false;
        String type = item.path("type").asString("");
        if (!type.isEmpty() && !"text".equals(type) && !"input_text".equals(type)) return false;
        for (Map.Entry<String, JsonNode> e : item.properties()) {
            String k = e.getKey();
            if (!"type".equals(k) && !"text".equals(k) && !"cache_control".equals(k)) {
                return false;
            }
        }
        return true;
    }

    private String buildPrefixHash(String toolsCanonical, String systemCanonical, JsonNode firstMessage) {
        String firstCanonical = firstMessage == null ? "" : json.writeValueAsString(normalizeForHash(firstMessage));
        if (toolsCanonical.isEmpty() && systemCanonical.isEmpty() && firstCanonical.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (!toolsCanonical.isEmpty()) sb.append("tools:").append(toolsCanonical).append('\n');
        if (!systemCanonical.isEmpty()) sb.append("system:").append(systemCanonical).append('\n');
        if (!firstCanonical.isEmpty()) sb.append("first:").append(firstCanonical);
        return shortSha256(sb.toString());
    }

    /** 递归规范化节点用于哈希：按键字典序重排 ObjectNode，并剥离易变的 {@code cache_control} 字段。 */
    private static JsonNode normalizeForHash(JsonNode node) {
        if (node == null || node.isNull()) return JsonNodeFactory.instance.nullNode();
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                if ("cache_control".equals(e.getKey())) continue;
                sorted.put(e.getKey(), normalizeForHash(e.getValue()));
            }
            ObjectNode out = JsonNodeFactory.instance.objectNode();
            for (Map.Entry<String, JsonNode> e : sorted.entrySet()) {
                out.set(e.getKey(), e.getValue());
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = JsonNodeFactory.instance.arrayNode();
            for (JsonNode child : node) {
                out.add(normalizeForHash(child));
            }
            return out;
        }
        return node;
    }

    /** 生成脱敏并按上限截断的上游请求 JSON 快照。 */
    private String buildPreview(ObjectNode body) {
        JsonNode sanitized = sanitizeForPreview(body);
        String raw = json.writeValueAsString(sanitized);
        int limit = properties.maxPreviewChars();
        if (raw.length() <= limit) return raw;
        String suffix = "\n... [truncated, total " + raw.length() + " chars]";
        int cut = Math.max(0, limit - suffix.length());
        // 避免截断在 UTF-16 高低代理对中间导致乱码
        if (cut > 0 && Character.isHighSurrogate(raw.charAt(cut - 1))) {
            cut--;
        }
        return raw.substring(0, cut) + suffix;
    }

    /** 递归脱敏预览节点：替换 data:image/...;base64,... 与 Anthropic/Gemini 内联 base64 数据，避免大体积媒体膨胀日志表。 */
    private static JsonNode sanitizeForPreview(JsonNode node) {
        if (node == null || node.isNull()) return JsonNodeFactory.instance.nullNode();
        if (node.isString()) {
            return JsonNodeFactory.instance.stringNode(redactBase64DataUri(node.asString("")));
        }
        if (node.isArray()) {
            ArrayNode out = JsonNodeFactory.instance.arrayNode();
            for (JsonNode child : node) {
                out.add(sanitizeForPreview(child));
            }
            return out;
        }
        if (node.isObject()) {
            boolean isInlineMediaObject = "base64".equals(node.path("type").asString(""))
                    || node.has("media_type")
                    || node.has("mimeType")
                    || node.has("mime_type");
            ObjectNode out = JsonNodeFactory.instance.objectNode();
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                String k = e.getKey();
                JsonNode v = e.getValue();
                if (isInlineMediaObject && "data".equals(k) && v.isString()
                        && v.asString("").length() >= INLINE_MEDIA_REDACT_MIN_LEN) {
                    out.put(k, "<base64 data redacted: " + v.asString("").length() + " chars>");
                } else {
                    out.set(k, sanitizeForPreview(v));
                }
            }
            return out;
        }
        return node;
    }

    private static String redactBase64DataUri(String value) {
        if (value == null || !value.startsWith("data:")) return value;
        int marker = value.indexOf(";base64,");
        if (marker < 0) return value;
        int payloadStart = marker + ";base64,".length();
        int payloadLen = value.length() - payloadStart;
        if (payloadLen < BASE64_DATA_REDACT_MIN_LEN) return value;
        return value.substring(0, payloadStart) + "<redacted: " + payloadLen + " chars>";
    }

    private static String shortSha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, HASH_HEX_LENGTH);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private record ExtractedPrefix(String systemCanonical, JsonNode firstMessage, Integer messageCount) {}
}
