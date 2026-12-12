package com.lynn.gateway.upstream.sdk;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Spring Boot 4（Jackson 3 {@code tools.jackson}）与各官方 SDK 内部 Jackson 2 / Map 模型之间的轻量转换工具。
 */
public final class SdkJsonBridge {
    private static final JsonMapper JACKSON3 = JsonMapper.builder().build();
    private static final com.fasterxml.jackson.databind.ObjectMapper JACKSON2 =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private SdkJsonBridge() {}

    /** Jackson 3 JsonNode → Jackson 2 JsonNode（供 OpenAI / Anthropic / Z.AI SDK 使用）。 */
    public static com.fasterxml.jackson.databind.JsonNode toJackson2(JsonNode node) {
        if (node == null || node.isNull()) return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        try {
            return JACKSON2.readTree(node.toString());
        } catch (IOException e) {
            return com.fasterxml.jackson.databind.node.TextNode.valueOf(node.toString());
        }
    }

    /** Jackson 3 JsonNode → 原始 Java Map/List/基础类型（供 Google GenAI / Z.AI SDK 使用）。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> toMap(JsonNode node) {
        if (node == null || !node.isObject()) return Collections.emptyMap();
        try {
            return JACKSON2.readValue(node.toString(), LinkedHashMap.class);
        } catch (IOException e) {
            return Collections.emptyMap();
        }
    }

    /** 原始 Java Map/Object → Jackson 3 JsonNode。 */
    public static JsonNode fromObject(Object value) {
        if (value == null) return JsonNodeFactory.instance.objectNode();
        try {
            return JACKSON3.readTree(JACKSON2.writeValueAsString(value));
        } catch (IOException | JacksonException e) {
            return JsonNodeFactory.instance.objectNode();
        }
    }

    /** JSON 字符串 → Jackson 3 JsonNode（非法 JSON 时包装为 {"_raw": ...}）。 */
    public static JsonNode parseObjectOrWrap(String raw) {
        if (raw == null || raw.isBlank()) return JsonNodeFactory.instance.objectNode();
        try {
            JsonNode node = JACKSON3.readTree(raw);
            return node.isObject() ? node : JsonNodeFactory.instance.objectNode().set("value", node);
        } catch (JacksonException e) {
            return JsonNodeFactory.instance.objectNode().put("_raw", raw);
        }
    }

    /** Jackson 2 JsonNode → Jackson 3 JsonNode。 */
    public static JsonNode fromJackson2(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) return JsonNodeFactory.instance.objectNode();
        try {
            return JACKSON3.readTree(JACKSON2.writeValueAsString(node));
        } catch (IOException | JacksonException e) {
            return JsonNodeFactory.instance.objectNode();
        }
    }

    /** 判断异常链中是否包含连接/读超时异常。 */
    public static boolean isTimeout(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof SocketTimeoutException || cur instanceof HttpTimeoutException) return true;
            String name = cur.getClass().getSimpleName();
            if ("TimeoutException".equals(name) || "InterruptedIOException".equals(name)) return true;
        }
        return false;
    }

    /** 生成 12 位短随机 ID，供无上游 ID 的响应与工具调用兜底使用。 */
    public static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /** 将字符串或任意对象转成可安全放入 SDK 的 Map。 */
    public static Map<String, Object> sanitizeGeminiSchemaMap(JsonNode schema) {
        if (schema == null || !schema.isObject()) return Collections.emptyMap();
        Map<String, Object> raw = toMap(schema);
        return stripGeminiUnsupportedKeys(raw);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stripGeminiUnsupportedKeys(Map<String, Object> schema) {
        Map<String, Object> clean = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : schema.entrySet()) {
            String key = e.getKey();
            if ("$schema".equals(key) || "additionalProperties".equals(key)) continue;
            Object val = e.getValue();
            switch (val) {
                case Map<?, ?> propsMap when "properties".equals(key) -> {
                    Map<String, Object> cleanProps = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> pe : propsMap.entrySet()) {
                        Object pv = pe.getValue();
                        cleanProps.put(String.valueOf(pe.getKey()),
                                pv instanceof Map<?, ?> m ? stripGeminiUnsupportedKeys((Map<String, Object>) m) : pv);
                    }
                    clean.put(key, cleanProps);
                }
                case Map<?, ?> itemMap when "items".equals(key) ->
                        clean.put(key, stripGeminiUnsupportedKeys((Map<String, Object>) itemMap));
                case null, default -> clean.put(key, val);
            }
        }
        return clean;
    }
}
