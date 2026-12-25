package com.lynn.gateway.billing;

import tools.jackson.databind.JsonNode;

/** 上游没有返回用量时的 Token 粗估：英文约 4 字符一个 Token，中文等约 1.5 字符一个。 */
public final class TokenEstimator {
    /** 图片等二进制内容按固定值估，不按 base64 长度。 */
    private static final int BINARY_TOKENS = 1000;
    private static final int BINARY_MIN_LENGTH = 1024;

    private TokenEstimator() {}

    public static double ofText(CharSequence text) {
        if (text == null) return 0;
        int ascii = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < 128) ascii++;
        }
        return ascii / 4.0 + (text.length() - ascii) / 1.5;
    }

    /** 累加 JSON 里全部字符串值与字段名（工具 schema 的字段名同样会进提示词）。 */
    public static double ofJson(JsonNode node) {
        if (node == null) return 0;
        if (node.isString()) {
            String s = node.asString();
            return looksBinary(s) ? BINARY_TOKENS : ofText(s);
        }
        double sum = 0;
        if (node.isObject()) {
            for (var e : node.properties()) sum += e.getKey().length() / 4.0 + ofJson(e.getValue());
        } else {
            for (JsonNode child : node) sum += ofJson(child);
        }
        return sum;
    }

    private static boolean looksBinary(String s) {
        return s.length() >= BINARY_MIN_LENGTH && (s.startsWith("data:") || s.lastIndexOf(' ', BINARY_MIN_LENGTH) < 0
                && s.substring(0, BINARY_MIN_LENGTH).chars().allMatch(c -> c < 128 && c > 32));
    }
}
