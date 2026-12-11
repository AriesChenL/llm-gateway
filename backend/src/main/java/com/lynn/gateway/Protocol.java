package com.lynn.gateway;

import jakarta.servlet.http.HttpServletRequest;
import java.net.http.HttpRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Wire differences between the two client/upstream protocols. Requests are passed through, never converted. */
public enum Protocol {
    OPENAI("/v1/chat/completions"),
    ANTHROPIC("/v1/messages");

    public final String path;

    Protocol(String path) {
        this.path = path;
    }

    public String dbName() {
        return name().toLowerCase();
    }

    public String clientKey(HttpServletRequest req) {
        String auth = req.getHeader("Authorization");
        String bearer = auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7).trim() : null;
        return this == ANTHROPIC && req.getHeader("x-api-key") != null ? req.getHeader("x-api-key") : bearer;
    }

    /** Make the upstream report usage on streams; without it we cannot bill or trace tokens. */
    public void prepare(ObjectNode body, boolean stream) {
        if (this == OPENAI && stream) {
            ObjectNode opts = body.path("stream_options").isObject()
                    ? (ObjectNode) body.get("stream_options") : body.putObject("stream_options");
            opts.put("include_usage", true);
        }
    }

    public void auth(HttpRequest.Builder b, String upstreamKey, HttpServletRequest client) {
        if (this == OPENAI) {
            b.header("Authorization", "Bearer " + upstreamKey);
            return;
        }
        b.header("x-api-key", upstreamKey);
        String version = client.getHeader("anthropic-version");
        b.header("anthropic-version", version != null ? version : "2023-06-01");
        String beta = client.getHeader("anthropic-beta");
        if (beta != null) b.header("anthropic-beta", beta);
    }

    /** Conversation start used for channel affinity: same conversation lands on the same upstream account. */
    public String affinitySource(ObjectNode body) {
        JsonNode messages = body.path("messages");
        if (this == ANTHROPIC) return body.path("system").toString() + messages.path(0).toString();
        // leading system/developer messages + the first other message; stable from turn 1 onward
        StringBuilder sb = new StringBuilder();
        for (JsonNode m : messages) {
            sb.append(m);
            String role = m.path("role").asString("");
            if (!role.equals("system") && !role.equals("developer")) break;
        }
        return sb.toString();
    }

    /**
     * Reads usage from a full response or a single stream event into {@code u}.
     * OpenAI: prompt_tokens includes cached tokens. Anthropic: input_tokens excludes cache tokens,
     * and message_delta usage is cumulative, so present fields overwrite.
     */
    public void readUsage(JsonNode n, Trace.Usage u) {
        if (this == OPENAI) {
            JsonNode us = n.path("usage");
            if (!us.isObject()) return;
            JsonNode details = us.path("prompt_tokens_details");
            u.cacheRead = details.path("cached_tokens").asLong(0);
            u.cacheWrite = details.path("cache_write_tokens").asLong(0);
            // shortcut: assumes prompt_tokens also counts cache_write_tokens (OpenAI docs don't say), verify against a real bill
            u.input = Math.max(0, us.path("prompt_tokens").asLong(0) - u.cacheRead - u.cacheWrite);
            u.output = us.path("completion_tokens").asLong(0);
            return;
        }
        JsonNode us = n.has("message") ? n.path("message").path("usage") : n.path("usage");
        if (!us.isObject()) return;
        if (us.path("input_tokens").isNumber()) u.input = us.get("input_tokens").asLong();
        if (us.path("output_tokens").isNumber()) u.output = us.get("output_tokens").asLong();
        if (us.path("cache_read_input_tokens").isNumber()) u.cacheRead = us.get("cache_read_input_tokens").asLong();
        if (us.path("cache_creation_input_tokens").isNumber()) u.cacheWrite = us.get("cache_creation_input_tokens").asLong();
    }

    public String errorJson(String type, String message) {
        String msg = message.replace("\\", "\\\\").replace("\"", "\\\"");
        return this == OPENAI
                ? "{\"error\":{\"type\":\"" + type + "\",\"message\":\"" + msg + "\"}}"
                : "{\"type\":\"error\",\"error\":{\"type\":\"" + type + "\",\"message\":\"" + msg + "\"}}";
    }
}
