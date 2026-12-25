package com.lynn.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** 跨协议转发：按真实客户端的写法发请求，断言上游实际收到的内容与客户端实际读到的内容。 */
class CrossProtocolIntegrationTest extends RelayTestSupport {
    static final String TOOLS = "[{\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"parameters\":{\"type\":\"object\",\"properties\":{\"city\":{\"$ref\":\"#/$defs/City\"}},\"$defs\":{\"City\":{\"type\":\"string\"}}}}}]";
    static final String CLAUDE_TOOLS = "[{\"name\":\"get_weather\",\"input_schema\":{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}}]";
    static final String CHAT_JSON = "{\"id\":\"c\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}";
    static final String CLAUDE_JSON = "{\"id\":\"m\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":10,\"output_tokens\":2}}";
    static final String GEMINI_JSON = "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":10,\"candidatesTokenCount\":2}}";
    static final String RESPONSES_JSON = "{\"id\":\"r\",\"object\":\"response\",\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}],\"usage\":{\"input_tokens\":10,\"output_tokens\":2}}";

    Upstream serve(String protocol, String body) throws Exception {
        Upstream u = jsonUpstream(200, body);
        if (body.startsWith("data:") || body.startsWith("event:")) u.contentType = "text/event-stream";
        channel(protocol, u, "k", "gpt-x", Map.of("gpt-x", switch (protocol) {
            case "gemini" -> "gemini-3-flash";
            case "anthropic" -> "claude-sonnet-4-6";
            case "deepseek" -> "deepseek-v4-pro";
            case "glm" -> "glm-5.3";
            case "kimi" -> "kimi-k3.1-pro";
            case "qwen" -> "qwen4-max";
            case "openrouter" -> "anthropic/claude-sonnet-4.6";
            default -> "gpt-4.1";
        }), 0);
        return u;
    }

    JsonNode sent(Upstream u) {
        return json.readTree(u.bodies.getLast());
    }

    JsonNode ok(HttpResponse<String> r) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return json.readTree(r.body());
    }

    HttpResponse<String> chat(JsonNode body) throws Exception {
        return post("/v1/chat/completions", body.toString(), "Authorization", "Bearer " + KEY);
    }

    HttpResponse<String> chatJson(String body) throws Exception {
        return post("/v1/chat/completions", body, "Authorization", "Bearer " + KEY);
    }

    HttpResponse<String> messages(String body) throws Exception {
        return post("/v1/messages", body, "x-api-key", KEY);
    }

    HttpResponse<String> responses(String body) throws Exception {
        return post("/v1/responses", body, "Authorization", "Bearer " + KEY);
    }

    static List<JsonNode> dataOf(tools.jackson.databind.json.JsonMapper json, String sse) {
        List<JsonNode> out = new ArrayList<>();
        for (String line : sse.split("\n")) {
            if (line.startsWith("data: {")) out.add(json.readTree(line.substring(6)));
        }
        return out;
    }

    // ---------- Kimi ----------

    @Test
    void kimiToolLoop_keepsReasoningAndDropsFixedSamplingParams() throws Exception {
        Upstream u = serve("kimi", """
                {"id":"k","choices":[{"index":0,"message":{"role":"assistant","reasoning_content":"think","content":"ok"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":100,"completion_tokens":5,"cached_tokens":60,"prompt_tokens_details":{"cache_write_tokens":30}}}""");
        HttpResponse<String> r = messages("""
                {"model":"gpt-x","max_tokens":100,"temperature":0.2,"top_p":0.5,"tools":%s,"tool_choice":{"type":"tool","name":"get_weather"},
                 "messages":[{"role":"user","content":"weather?"},
                 {"role":"assistant","content":[{"type":"tool_use","id":"call_1","name":"get_weather","input":{"city":"SH"}}]},
                 {"role":"user","content":[{"type":"tool_result","tool_use_id":"call_1","content":"sunny"}]}]}"""
                .formatted(CLAUDE_TOOLS.replace("[{", "[{\"name\":\"other\",\"input_schema\":{\"type\":\"object\"}},{")));
        ok(r);

        JsonNode sent = sent(u);
        assertThat(u.headers.getLast()).containsEntry("path", "/v1/chat/completions");
        assertThat(sent.path("max_completion_tokens").asInt()).isEqualTo(100);
        assertThat(sent.has("max_tokens") || sent.has("temperature") || sent.has("top_p")).isFalse();
        // 客户端没带思考内容：补占位，否则 Kimi 直接 400
        assertThat(sent.at("/messages/1/reasoning_content").asString()).isEqualTo(" ");
        // 思考时不能指定工具：只留这一个并要求必须调用
        assertThat(sent.path("tool_choice").asString()).isEqualTo("required");
        assertThat(sent.path("tools")).hasSize(1);
        assertThat(sent.at("/tools/0/function/name").asString()).isEqualTo("get_weather");

        var log = log(r);
        assertThat(log.cacheReadTokens()).isEqualTo(60);
        assertThat(log.cacheWriteTokens()).isEqualTo(30);
        assertThat(log.inputTokens()).isEqualTo(10);
    }

    @Test
    void kimiStream_countsUsageOnceAndKeepsThinking() throws Exception {
        Upstream u = serve("kimi", """
                data: {"id":"k","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"hmm"}}]}

                data: {"id":"k","choices":[{"index":0,"delta":{"content":"hi"}}]}

                data: {"id":"k","choices":[{"index":0,"delta":{},"finish_reason":"stop","usage":{"prompt_tokens":10,"completion_tokens":5}}]}

                data: {"id":"k","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}

                data: [DONE]

                """);
        HttpResponse<String> r = chatJson("{\"model\":\"gpt-x\",\"stream\":true,\"reasoning_effort\":\"medium\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertThat(r.body()).contains("\"reasoning_content\":\"hmm\"").contains("\"content\":\"hi\"");
        assertThat(sent(u).at("/stream_options/include_usage").asBoolean()).isTrue();
        assertThat(sent(u).path("reasoning_effort").asString()).isEqualTo("high");
        assertThat(log(r).inputTokens()).isEqualTo(10);
        assertThat(log(r).outputTokens()).isEqualTo(5);
    }

    // ---------- Qwen ----------

    @Test
    void qwen_mapsThinkingToolChoiceAndCacheUsage() throws Exception {
        Upstream u = serve("qwen", """
                {"id":"q","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":100,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":60,"cache_creation_input_tokens":30,"cache_write_tokens":30}}}""");
        String base = "{\"model\":\"gpt-x\",\"tools\":" + TOOLS + ",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]";
        HttpResponse<String> r = chatJson(base + ",\"tool_choice\":\"required\",\"reasoning_effort\":\"xhigh\"}");
        ok(r);
        assertThat(sent(u).has("tool_choice")).isFalse();
        assertThat(sent(u).path("reasoning_effort").asString()).isEqualTo("max");
        assertThat(sent(u).has("stream_options")).isFalse();
        // 两个写入字段是同一个数，不能重复计费
        assertThat(log(r).cacheWriteTokens()).isEqualTo(30);
        assertThat(log(r).inputTokens()).isEqualTo(10);

        ok(chatJson(base + ",\"tool_choice\":{\"type\":\"function\",\"function\":{\"name\":\"get_weather\"}},\"reasoning_effort\":\"high\"}"));
        assertThat(sent(u).path("enable_thinking").asBoolean(true)).isFalse();
        assertThat(sent(u).has("reasoning_effort")).isFalse();

        ok(chatJson(base + ",\"response_format\":{\"type\":\"json_object\"}}"));
        assertThat(sent(u).path("messages").toString()).containsIgnoringCase("json");
    }

    @Test
    void qwenRateLimit_isNotMistakenForAnEmptyAccount() throws Exception {
        Upstream limited = serve("qwen", "{\"error\":{\"message\":\"You exceeded your current quota, please check your plan and billing details.\",\"code\":\"insufficient_quota\"}}");
        limited.status = 429;
        chatJson("{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        limited.status = 200;
        limited.response = CHAT_JSON;
        ok(chatJson("{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
    }

    @Test
    void emptyUpstreamAccount_switchesToTheNextChannel() throws Exception {
        // 百炼欠费是 400，DeepSeek 与 OpenRouter 是 402，都不是调用方的错
        Upstream arrears = serve("qwen", "{\"error\":{\"message\":\"Access denied, please make sure your account is in good standing.\",\"code\":\"Arrearage\"}}");
        arrears.status = 400;
        Upstream broke = serve("deepseek", "{\"error\":{\"message\":\"no money\"}}");
        broke.status = 402;
        Upstream healthy = jsonUpstream(200, CHAT_JSON);
        channel("openai", healthy, "k", "gpt-x", Map.of(), -10);
        ok(chatJson("{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertThat(arrears.bodies).hasSize(1);
        assertThat(broke.bodies).hasSize(1);
    }

    // ---------- OpenRouter ----------

    @Test
    void openRouter_servesEveryIngressProtocolUntouched() throws Exception {
        Upstream u = serve("openrouter", CLAUDE_JSON.replace("\"input_tokens\":10", "\"input_tokens\":10,\"cache_read_input_tokens\":90"));
        HttpResponse<String> claude = messages("""
                {"model":"gpt-x","max_tokens":100,"system":[{"type":"text","text":"s","cache_control":{"type":"ephemeral"}}],
                 "messages":[{"role":"user","content":"q"},{"role":"assistant","content":[{"type":"thinking","thinking":"t","signature":"real-signature"},{"type":"text","text":"a"}]},{"role":"user","content":"hi"}]}""");
        ok(claude);
        assertThat(u.headers.getLast()).containsEntry("path", "/v1/messages");
        assertThat(sent(u).at("/system/0/cache_control/type").asString()).isEqualTo("ephemeral");
        assertThat(sent(u).at("/messages/1/content/0/signature").asString()).isEqualTo("real-signature");
        assertThat(sent(u).path("model").asString()).isEqualTo("anthropic/claude-sonnet-4.6");
        assertThat(log(claude).cacheReadTokens()).isEqualTo(90);

        u.response = CHAT_JSON;
        ok(chatJson("{\"model\":\"gpt-x\",\"provider\":{\"sort\":\"price\"},\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertThat(u.headers.getLast()).containsEntry("path", "/v1/chat/completions").containsEntry("authorization", "Bearer k");
        assertThat(sent(u).at("/provider/sort").asString()).isEqualTo("price");

        u.response = RESPONSES_JSON;
        ok(responses("{\"model\":\"gpt-x\",\"input\":\"hi\"}"));
        assertThat(u.headers.getLast()).containsEntry("path", "/v1/responses");
    }

    @Test
    void openRouterStream_toleratesCommentsAndRepeatedFinishReason() throws Exception {
        Upstream u = serve("openrouter", """
                data: {"id":"o","choices":[{"index":0,"delta":{"role":"assistant","content":"hi"}}]}

                data: {"id":"o","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                data: {"id":"o","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"cost":0.1}}

                data: [DONE]

                """);
        u.response = ": OPENROUTER PROCESSING\n\n" + u.response;
        HttpResponse<String> r = chatJson("{\"model\":\"gpt-x\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("hi").contains("[DONE]");
        assertThat(log(r).outputTokens()).isEqualTo(5);
        assertThat(log(r).error()).isNull();
    }

    // ---------- DeepSeek ----------

    @Test
    void deepSeekToolLoop_sendsBackEveryReasoningContent() throws Exception {
        Upstream u = serve("deepseek", CHAT_JSON);
        String history = """
                {"model":"gpt-x","tools":%s,"messages":[{"role":"user","content":"weather?"},
                 {"role":"assistant","content":null,"reasoning_content":"I should call the tool","tool_calls":[{"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{\\"city\\":\\"SH\\"}"}}]},
                 {"role":"tool","tool_call_id":"call_1","content":"sunny"}]}""".formatted(TOOLS);

        ok(chatJson(history));
        assertThat(sent(u).at("/messages/1/reasoning_content").asString()).isEqualTo("I should call the tool");
        assertThat(sent(u).has("thinking")).isFalse();

        // 客户端没有回传思考内容：关闭思考，而不是发出去等 400
        ok(chatJson(history.replace("\"reasoning_content\":\"I should call the tool\",", "")));
        assertThat(sent(u).at("/thinking/type").asString()).isEqualTo("disabled");
        assertThat(sent(u).at("/messages/1").has("reasoning_content")).isFalse();

        // 思考时不支持强制调用工具：关闭思考来满足客户端的要求
        ok(chatJson(history.replace("\"messages\"", "\"tool_choice\":\"required\",\"messages\"")));
        assertThat(sent(u).at("/thinking/type").asString()).isEqualTo("disabled");
    }

    @Test
    void claudeClientOnDeepSeek_thinkingSurvivesTheRoundTrip() throws Exception {
        Upstream u = serve("deepseek", """
                data: {"id":"d","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"plan: call tool"}}]}

                data: {"id":"d","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_9","type":"function","function":{"name":"get_weather","arguments":"{\\"city\\":\\"SH\\"}"}}]}}]}

                data: {"id":"d","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}

                data: [DONE]

                """);
        HttpResponse<String> first = messages("{\"model\":\"gpt-x\",\"max_tokens\":100,\"stream\":true,\"tools\":" + CLAUDE_TOOLS
                + ",\"messages\":[{\"role\":\"user\",\"content\":\"weather?\"}]}");
        String thinking = "";
        String signature = "";
        for (JsonNode e : dataOf(json, first.body())) {
            thinking += e.at("/delta/thinking").asString("");
            signature += e.at("/delta/signature").asString("");
        }
        assertThat(thinking).isEqualTo("plan: call tool");
        assertThat(signature).isNotEmpty();

        String next = """
                {"model":"gpt-x","max_tokens":100,"tools":%s,"messages":[{"role":"user","content":"weather?"},
                 {"role":"assistant","content":[{"type":"thinking","thinking":"%s","signature":"%s"},{"type":"tool_use","id":"call_9","name":"get_weather","input":{"city":"SH"}}]},
                 {"role":"user","content":[{"type":"tool_result","tool_use_id":"call_9","content":"sunny"}]}]}""".formatted(CLAUDE_TOOLS, thinking, signature);
        u.contentType = "application/json";
        u.response = CHAT_JSON;
        ok(messages(next));
        assertThat(sent(u).at("/messages/1/reasoning_content").asString()).isEqualTo("plan: call tool");

        // 同一段会话之后换到官方 Anthropic 渠道：网关补的签名不能带过去，否则会被判无效
        channels.deleteAll();
        caches.getCache("channels").clear();
        Upstream claude = serve("anthropic", CLAUDE_JSON);
        ok(messages(next));
        assertThat(sent(claude).at("/messages/1/content")).hasSize(1);
        assertThat(sent(claude).at("/messages/1/content/0/type").asString()).isEqualTo("tool_use");
    }

    // ---------- Gemini ----------

    @Test
    void geminiThoughtSignature_survivesTheRoundTripAndIsHiddenFromOtherUpstreams() throws Exception {
        String signature = "AbC+/9==signature";
        Upstream u = serve("gemini", """
                {"candidates":[{"content":{"parts":[{"functionCall":{"name":"get_weather","args":{"city":"SH"}},"thoughtSignature":"%s"},
                 {"functionCall":{"name":"get_weather","args":{"city":"BJ"}}}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":2}}""".formatted(signature));
        ObjectNode request = (ObjectNode) json.readTree("{\"model\":\"gpt-x\",\"tools\":" + TOOLS + ",\"messages\":[{\"role\":\"user\",\"content\":\"weather?\"}]}");
        JsonNode assistant = ok(chat(request)).at("/choices/0/message");
        assertThat(sent(u).at("/tools/0/functionDeclarations/0/parametersJsonSchema/$defs/City/type").asString()).isEqualTo("string");

        request.withArray("/messages").add(assistant);
        for (JsonNode call : assistant.path("tool_calls")) {
            request.withArray("/messages").addObject().put("role", "tool").put("tool_call_id", call.path("id").asString()).put("content", "sunny");
        }
        u.response = GEMINI_JSON;
        ok(chat(request));
        JsonNode contents = sent(u).path("contents");
        assertThat(contents.at("/1/parts/0/thoughtSignature").asString()).isEqualTo(signature);
        assertThat(contents.at("/1/parts/1").has("thoughtSignature")).isFalse();
        assertThat(contents.at("/2/parts/0/functionResponse/name").asString()).isEqualTo("get_weather");

        for (String protocol : List.of("openai", "anthropic")) {
            channels.deleteAll();
            caches.getCache("channels").clear();
            Upstream other = serve(protocol, protocol.equals("openai") ? CHAT_JSON : CLAUDE_JSON);
            ok(chat(request));
            assertThat(other.bodies.getLast()).as(protocol).doesNotContain("__sig_");
            JsonNode body = sent(other);
            String callId = body.at(protocol.equals("openai") ? "/messages/1/tool_calls/0/id" : "/messages/1/content/0/id").asString();
            String resultId = body.at(protocol.equals("openai") ? "/messages/2/tool_call_id" : "/messages/2/content/0/tool_use_id").asString();
            assertThat(callId).isNotEmpty().isEqualTo(resultId);
        }
    }

    @Test
    void geminiGetsThePlaceholderSignatureForToolCallsMadeByOtherModels() throws Exception {
        Upstream u = serve("gemini", GEMINI_JSON);
        ok(messages("""
                {"model":"gpt-x","max_tokens":100,"tools":%s,"messages":[{"role":"user","content":"hi"},
                 {"role":"assistant","content":[{"type":"tool_use","id":"toolu_1","name":"get_weather","input":{}}]},
                 {"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1","content":[{"type":"text","text":"see image"},{"type":"image","source":{"type":"base64","media_type":"image/png","data":"QUJD"}}]}]}]}""".formatted(CLAUDE_TOOLS)));
        JsonNode contents = sent(u).path("contents");
        assertThat(contents.at("/1/parts/0/thoughtSignature").asString()).isEqualTo("skip_thought_signature_validator");
        assertThat(contents.at("/2/parts/0/functionResponse/response/result").asString()).isEqualTo("see image");
        assertThat(contents.at("/2/parts/1/inlineData/data").asString()).isEqualTo("QUJD");
    }

    // ---------- GLM ----------

    @Test
    void glmParallelStreamingToolCallsStaySeparate() throws Exception {
        Upstream u = serve("glm", """
                data: {"id":"g","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"a","type":"function","function":{"name":"get_weather","arguments":"{\\"city\\":\\"SH\\"}"}}]}}]}

                data: {"id":"g","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"b","type":"function","function":{"name":"get_weather","arguments":"{\\"city\\":\\"BJ\\"}"}}]}}]}

                data: {"id":"g","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}

                data: [DONE]

                """);
        HttpResponse<String> r = chatJson("""
                {"model":"gpt-x","stream":true,"tool_choice":"required","reasoning_effort":"medium","response_format":{"type":"json_object"},"tools":%s,"messages":[{"role":"user","content":"hi"},
                 {"role":"assistant","content":null,"tool_calls":[{"id":"x","type":"function","function":{"name":"get_weather","arguments":"{\\"city\\":\\"GZ\\"}"}}]},
                 {"role":"tool","tool_call_id":"x","content":"rain"}]}""".formatted(TOOLS));

        Map<Integer, String> args = new java.util.TreeMap<>();
        for (JsonNode e : dataOf(json, r.body())) {
            for (JsonNode tc : e.at("/choices/0/delta/tool_calls")) {
                args.merge(tc.path("index").asInt(), tc.at("/function/arguments").asString(), String::concat);
            }
        }
        assertThat(args).containsEntry(0, "{\"city\":\"SH\"}").containsEntry(1, "{\"city\":\"BJ\"}");
        JsonNode body = sent(u);
        assertThat(body.has("tool_choice")).isFalse();
        assertThat(body.path("reasoning_effort").asString()).isEqualTo("high");
        assertThat(body.at("/response_format/type").asString()).isEqualTo("json_object");
        JsonNode call = body.path("messages").valueStream().filter(m -> m.has("tool_calls")).findFirst().orElseThrow();
        assertThat(call.at("/tool_calls/0/function/arguments").isString()).isTrue();
    }

    // ---------- 图片、文件与可选能力 ----------

    @Test
    void toolResultImagesAndDocumentsReachChatUpstreams() throws Exception {
        Upstream u = serve("openai", CHAT_JSON);
        ok(messages("""
                {"model":"gpt-x","max_tokens":100,"tools":%s,"messages":[
                 {"role":"user","content":[{"type":"document","title":"a.pdf","source":{"type":"base64","media_type":"application/pdf","data":"UERG"}},{"type":"text","text":"read it"}]},
                 {"role":"assistant","content":[{"type":"tool_use","id":"t1","name":"get_weather","input":{}},{"type":"tool_use","id":"t2","name":"get_weather","input":{}}]},
                 {"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":"QUJD"}}]},{"type":"tool_result","tool_use_id":"t2","content":"two"}]},
                 {"role":"system","content":"reminder: be brief"}]}""".formatted(CLAUDE_TOOLS)));

        JsonNode m = sent(u).path("messages");
        assertThat(m.at("/0/content/0/file/file_data").asString()).isEqualTo("data:application/pdf;base64,UERG");
        assertThat(m.at("/2/role").asString()).isEqualTo("tool");
        assertThat(m.at("/3/role").asString()).isEqualTo("tool");
        assertThat(m.at("/4/content/0/image_url/url").asString()).isEqualTo("data:image/png;base64,QUJD");
        assertThat(sent(u).toString()).contains("\"role\":\"system\",\"content\":\"reminder: be brief\"");
    }

    @Test
    void structuredOutputAndEffortAreTranslatedForEveryUpstream() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"additionalProperties\":false}";
        String chat = "{\"model\":\"gpt-x\",\"reasoning_effort\":\"low\",\"response_format\":{\"type\":\"json_schema\",\"json_schema\":{\"name\":\"n\",\"strict\":true,\"schema\":" + schema + "}},\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        Upstream claude = serve("anthropic", CLAUDE_JSON);
        ok(chatJson(chat));
        assertThat(sent(claude).at("/output_config/format/schema").toString()).isEqualTo(schema);
        assertThat(sent(claude).at("/output_config/effort").asString()).isEqualTo("low");
        reset();
        Upstream gemini = serve("gemini", GEMINI_JSON);
        ok(chatJson(chat));
        assertThat(sent(gemini).at("/generationConfig/responseJsonSchema").toString()).isEqualTo(schema);
        assertThat(sent(gemini).at("/generationConfig/thinkingConfig/thinkingLevel").asString()).isEqualTo("LOW");
        reset();
        Upstream resp = serve("openai_responses", RESPONSES_JSON);
        ok(chatJson(chat));
        assertThat(sent(resp).at("/text/format/schema").toString()).isEqualTo(schema);
        assertThat(sent(resp).at("/reasoning/effort").asString()).isEqualTo("low");
        reset();
        Upstream deepseek = serve("deepseek", CHAT_JSON);
        ok(chatJson(chat));
        assertThat(sent(deepseek).at("/response_format/type").asString()).isEqualTo("json_object");
        assertThat(sent(deepseek).at("/messages/0/content").asString()).contains("JSON Schema").contains("\"a\"");
        reset();
        Upstream openai = serve("openai", CHAT_JSON);
        ok(messages("{\"model\":\"gpt-x\",\"max_tokens\":9,\"output_config\":{\"effort\":\"high\",\"format\":{\"type\":\"json_schema\",\"schema\":" + schema + "}},\"tool_choice\":{\"type\":\"auto\",\"disable_parallel_tool_use\":true},\"tools\":" + CLAUDE_TOOLS + ",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertThat(sent(openai).at("/response_format/json_schema/schema").toString()).isEqualTo(schema);
        assertThat(sent(openai).path("reasoning_effort").asString()).isEqualTo("high");
        assertThat(sent(openai).path("parallel_tool_calls").asBoolean(true)).isFalse();
    }

    void reset() {
        channels.deleteAll();
        caches.getCache("channels").clear();
    }

    @Test
    void whatTheUpstreamCannotDoIsAClearErrorNotASilentDrop() throws Exception {
        Upstream u = serve("anthropic", CLAUDE_JSON);
        HttpResponse<String> previous = responses("{\"model\":\"gpt-x\",\"previous_response_id\":\"resp_1\",\"input\":\"go on\"}");
        assertThat(previous.statusCode()).isEqualTo(400);
        assertThat(previous.body()).contains("previous_response_id");
        assertThat(chatJson("{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"input_audio\",\"input_audio\":{\"data\":\"QQ\",\"format\":\"wav\"}}]}]}").statusCode()).isEqualTo(400);
        reset();
        Upstream openai = serve("openai", CHAT_JSON);
        HttpResponse<String> search = messages("{\"model\":\"gpt-x\",\"max_tokens\":9,\"tools\":[{\"type\":\"web_search_20250305\",\"name\":\"web_search\"}],\"messages\":[{\"role\":\"user\",\"content\":\"news\"}]}");
        assertThat(search.statusCode()).isEqualTo(400);
        assertThat(search.body()).contains("web_search");
        assertThat(u.bodies).isEmpty();
        assertThat(openai.bodies).isEmpty();
    }

    // ---------- Codex ----------

    @Test
    void codexCustomAndNamespacedToolsWorkOnChatUpstreams() throws Exception {
        Upstream u = serve("openai", """
                data: {"id":"c","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"apply_patch","arguments":""}}]}}]}

                data: {"id":"c","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\\"input\\":\\"*** Begin"}}]}}]}

                data: {"id":"c","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":" Patch\\"}"}}]}}]}

                data: {"id":"c","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"c2","type":"function","function":{"name":"mcp_git__status","arguments":"{}"}}]}}]}

                data: {"id":"c","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}

                data: [DONE]

                """);
        HttpResponse<String> r = responses("""
                {"model":"gpt-x","stream":true,"tools":[{"type":"custom","name":"apply_patch","description":"edit files","format":{"type":"grammar","syntax":"lark","definition":"start: patch"}},
                  {"type":"namespace","name":"mcp_git","description":"git","tools":[{"type":"function","name":"status","parameters":{"type":"object","properties":{}}}]},{"type":"web_search"}],
                 "input":[{"type":"message","role":"user","content":[{"type":"input_text","text":"fix"}]},
                  {"type":"custom_tool_call","call_id":"p0","name":"apply_patch","input":"old patch"},{"type":"custom_tool_call_output","call_id":"p0","output":"done"},
                  {"type":"function_call","call_id":"p1","namespace":"mcp_git","name":"status","arguments":"{}"},{"type":"function_call_output","call_id":"p1","output":[{"type":"input_text","text":"clean"}]}]}""");

        JsonNode body = sent(u);
        assertThat(body.path("tools").valueStream().map(t -> t.at("/function/name").asString()).toList())
                .containsExactly("apply_patch", "mcp_git__status");
        assertThat(body.at("/tools/0/function/parameters/properties/input/description").asString()).contains("start: patch");
        assertThat(body.at("/messages/1/tool_calls/0/function/arguments").asString()).isEqualTo("{\"input\":\"old patch\"}");
        assertThat(body.at("/messages/2/content").asString()).isEqualTo("done");
        assertThat(body.at("/messages/3/tool_calls/0/function/name").asString()).isEqualTo("mcp_git__status");

        List<JsonNode> events = dataOf(json, r.body());
        JsonNode done = events.getLast().at("/response/output");
        assertThat(done.at("/0/type").asString()).isEqualTo("custom_tool_call");
        assertThat(done.at("/0/input").asString()).isEqualTo("*** Begin Patch");
        assertThat(done.at("/1/type").asString()).isEqualTo("function_call");
        assertThat(done.at("/1/namespace").asString()).isEqualTo("mcp_git");
        assertThat(done.at("/1/name").asString()).isEqualTo("status");
        assertThat(events).anyMatch(e -> "response.custom_tool_call_input.done".equals(e.path("type").asString()));
    }

    // ---------- OpenAI 客户端 → Anthropic ----------

    @Test
    void chatClientOnClaude_keepsSchemaMarksCacheAndFillsEmptyArguments() throws Exception {
        Upstream u = serve("anthropic", """
                event: message_start
                data: {"type":"message_start","message":{"id":"m","usage":{"input_tokens":10,"output_tokens":1}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"get_weather","input":{}}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":5}}

                event: message_stop
                data: {"type":"message_stop"}

                """);
        HttpResponse<String> r = chatJson("{\"model\":\"gpt-x\",\"stream\":true,\"temperature\":1.5,\"tools\":" + TOOLS + ",\"messages\":[{\"role\":\"system\",\"content\":\"s\"},{\"role\":\"user\",\"content\":\"hi\"}]}");

        String args = "";
        for (JsonNode e : dataOf(json, r.body())) args += e.at("/choices/0/delta/tool_calls/0/function/arguments").asString("");
        assertThat(args).isEqualTo("{}");
        JsonNode body = sent(u);
        assertThat(body.at("/tools/0/input_schema/$defs/City/type").asString()).isEqualTo("string");
        assertThat(body.path("max_tokens").asInt()).isEqualTo(32000);
        assertThat(body.path("temperature").asDouble()).isEqualTo(1.0);
        assertThat(body.at("/system/0/cache_control/type").asString()).isEqualTo("ephemeral");
        assertThat(body.at("/messages/0/content/0/cache_control/type").asString()).isEqualTo("ephemeral");
    }

    @Test
    void upstreamErrorsKeepTheirMeaningAcrossProtocols() throws Exception {
        Upstream claude = serve("anthropic", "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"prompt is too long: 250000 tokens > 200000 maximum\"}}");
        claude.status = 400;
        HttpResponse<String> chat = chatJson("{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertThat(chat.statusCode()).isEqualTo(400);
        assertThat(json.readTree(chat.body()).at("/error/code").asString()).isEqualTo("context_length_exceeded");
        assertThat(json.readTree(chat.body()).at("/error/type").asString()).isEqualTo("invalid_request_error");
        reset();
        Upstream openai = serve("openai", "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"maximum context length is 128000\"}}");
        openai.status = 400;
        openai.responseHeaders.put("x-should-retry", "false");
        HttpResponse<String> claudeSide = messages("{\"model\":\"gpt-x\",\"max_tokens\":9,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertThat(json.readTree(claudeSide.body()).at("/error/message").asString()).startsWith("prompt is too long");
        assertThat(claudeSide.headers().firstValue("x-should-retry")).contains("false");
    }

    // ---------- 模型目录与计数 ----------

    @Test
    void modelCatalogAndTokenCountingWorkForAnthropicClients() throws Exception {
        serve("openai", CHAT_JSON);
        HttpResponse<String> list = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/models?limit=1000"))
                .header("x-api-key", KEY).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(ok(list).path("has_more").asBoolean(true)).isFalse();
        assertThat(list.body()).contains("\"display_name\":\"gpt-x\"");
        HttpResponse<String> one = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/models/gpt-x"))
                .header("Authorization", "Bearer " + KEY).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(ok(one).path("id").asString()).isEqualTo("gpt-x");

        String body = "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"" + "word ".repeat(100) + "\"}]}";
        assertThat(ok(post("/v1/messages/count_tokens", body, "x-api-key", KEY)).path("input_tokens").asInt()).isBetween(80, 250);
        Upstream u = serve("anthropic", "{\"input_tokens\":123}");
        caches.getCache("channels").clear();
        assertThat(ok(post("/v1/messages/count_tokens", body, "x-api-key", KEY)).path("input_tokens").asInt()).isEqualTo(123);
        assertThat(u.headers.getLast()).containsEntry("path", "/v1/messages/count_tokens");
        assertThat(requestLogs.count()).isZero();
    }
}
