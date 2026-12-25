package com.lynn.gateway.relay;

import tools.jackson.databind.JsonNode;

/** 识别三种入口协议的响应里的失败与正常结束标记。 */
public final class StreamSignals {
    private StreamSignals() {}

    /** 上游在 200 响应里报告的错误信息；没有报错返回 null。 */
    public static String errorOf(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        JsonNode error = node.path("error");
        if (error.isMissingNode() || error.isNull()) error = node.path("response").path("error");
        String type = node.path("type").asString("");
        boolean reported = "error".equals(type) || "response.failed".equals(type)
                || (error.isObject() && !error.isEmpty()) || (error.isString() && !error.asString().isBlank());
        if (!reported) return null;
        String message = error.isString() ? error.asString() : error.path("message").asString(node.path("message").asString(""));
        return message.isBlank() ? "upstream reported an error" : message;
    }

    /** 是否带有正常结束标记；一直没等到就说明内容被截断了。 */
    static boolean isTerminal(JsonNode node) {
        for (JsonNode choice : node.path("choices")) {
            if (!choice.path("finish_reason").asString("").isEmpty()) return true;
        }
        return switch (node.path("type").asString("")) {
            case "message_stop", "response.completed", "response.incomplete" -> true;
            case "message_delta" -> !node.path("delta").path("stop_reason").asString("").isEmpty();
            default -> false;
        };
    }
}
