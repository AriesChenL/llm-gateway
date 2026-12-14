package com.lynn.gateway.upstream.sdk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.protocol.GlmChatAdapter;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.CanonicalTool;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import com.lynn.gateway.upstream.UpstreamClient;
import com.lynn.gateway.upstream.UpstreamProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 针对五大厂商官方 Java SDK 执行器的真实本地 HTTP Mock 闭环单测（不依赖 Docker 或外网）：
 * <ul>
 *   <li>Google GenAI SDK ({@code com.google.genai:google-genai})</li>
 *   <li>OpenAI SDK ({@code com.openai:openai-java}) 用于 OpenAI 与 DeepSeek</li>
 *   <li>Anthropic SDK ({@code com.anthropic:anthropic-java})</li>
 *   <li>Zhipu BigModel SDK ({@code ai.z.openapi:zai-sdk})</li>
 * </ul>
 */
class VendorSdkExecutorsTest {
    private final UpstreamProperties props = new UpstreamProperties(
            Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(5));
    private final JsonMapper json = JsonMapper.builder().build();
    private final List<HttpServer> servers = new CopyOnWriteArrayList<>();

    private record Captured(String method, String path, String query, Map<String, String> headers, String body) {}

    private static final class MockUpstream {
        final HttpServer server;
        final List<Captured> requests = new CopyOnWriteArrayList<>();
        volatile int status = 200;
        volatile String contentType = "application/json";
        volatile String responseBody = "{}";
        volatile Map<String, String> responseHeaders = Map.of();

        MockUpstream() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        private void handle(HttpExchange ex) throws IOException {
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> hdrs = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            ex.getRequestHeaders().forEach((k, v) -> {
                if (v != null && !v.isEmpty()) hdrs.put(k, v.getFirst());
            });
            requests.add(new Captured(
                    ex.getRequestMethod(),
                    ex.getRequestURI().getPath(),
                    ex.getRequestURI().getQuery(),
                    hdrs,
                    reqBody));
            byte[] out = responseBody.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", contentType);
            responseHeaders.forEach((k, v) -> ex.getResponseHeaders().set(k, v));
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }
    }

    private MockUpstream mockServer() throws IOException {
        MockUpstream m = new MockUpstream();
        servers.add(m.server);
        return m;
    }

    @AfterEach
    void tearDown() {
        servers.forEach(s -> s.stop(0));
        servers.clear();
    }

    private CanonicalRequest sampleRequest(String model, boolean stream) {
        JsonNode schema = json.readTree("""
                {"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}""");
        return new CanonicalRequest(
                model,
                stream,
                List.of(new CanonicalMessage(CanonicalMessage.Role.SYSTEM, List.of(new ContentPart.TextPart("Be brief.")))),
                List.of(new CanonicalMessage(CanonicalMessage.Role.USER, List.of(new ContentPart.TextPart("Hi")))),
                List.of(new CanonicalTool("get_weather", "Get weather", schema)),
                null,
                0.2,
                0.9,
                128,
                List.of(),
                Map.of());
    }

    @Test
    void geminiSdk_executesGenerateContentStreamAndListModelsViaOfficialGoogleGenAiSdk() throws Exception {
        MockUpstream u = mockServer();
        GeminiSdkExecutor executor = new GeminiSdkExecutor(props);
        try {
            Channel ch = new Channel(1, "gemini-official", "gemini", u.url(), "AIza-test-key", Map.of(), 10, 1);

            // 1. 非流式 generateContent
            u.responseBody = """
                    {
                      "responseId": "gem-resp-1",
                      "candidates": [{
                        "content": {
                          "role": "model",
                          "parts": [
                            {"text": "thinking...", "thought": true},
                            {"text": "Hello from Gemini SDK"}
                          ]
                        },
                        "finishReason": "STOP"
                      }],
                      "usageMetadata": {
                        "promptTokenCount": 500,
                        "candidatesTokenCount": 20,
                        "cachedContentTokenCount": 300,
                        "thoughtsTokenCount": 30
                      }
                    }""";

            CanonicalResponse res = executor.complete(ch, sampleRequest("gemini-2.5-pro", false), null);
            assertThat(res.content()).containsExactly(
                    new ContentPart.ReasoningPart("thinking..."),
                    new ContentPart.TextPart("Hello from Gemini SDK"));
            assertThat(res.stopReason()).isEqualTo(StopReason.STOP);
            assertThat(res.usage().inputTokens()).isEqualTo(200);
            assertThat(res.usage().cacheReadTokens()).isEqualTo(300);
            assertThat(res.usage().outputTokens()).isEqualTo(50);
            assertThat(res.usage().reasoningTokens()).isEqualTo(30);

            Captured req = u.requests.getFirst();
            assertThat(req.path()).isEqualTo("/v1beta/models/gemini-2.5-pro:generateContent");
            assertThat(req.query()).isNull();
            assertThat(req.headers().get("x-goog-api-key")).isEqualTo("AIza-test-key");
            JsonNode sent = json.readTree(req.body());
            assertThat(sent.path("systemInstruction").path("parts").get(0).path("text").asString()).isEqualTo("Be brief.");
            assertThat(sent.path("tools").get(0).path("functionDeclarations").get(0).path("name").asString())
                    .isEqualTo("get_weather");

            // 2. 流式 streamGenerateContent?alt=sse
            u.contentType = "text/event-stream";
            u.responseBody = """
                    data: {"responseId":"gem-s1","candidates":[{"content":{"role":"model","parts":[{"text":"plan","thought":true}]}}]}

                    data: {"responseId":"gem-s1","candidates":[{"content":{"role":"model","parts":[{"text":"Hi!"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":5,"cachedContentTokenCount":60,"thoughtsTokenCount":4}}

                    """;
            List<CanonicalStreamEvent> events = new ArrayList<>();
            executor.stream(ch, sampleRequest("gemini-2.5-pro", true), null, events::add);
            assertThat(u.requests.get(1).path()).isEqualTo("/v1beta/models/gemini-2.5-pro:streamGenerateContent");
            assertThat(u.requests.get(1).query()).contains("alt=sse");
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.ReasoningDelta(String text) && "plan".equals(text));
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.TextDelta(String text) && "Hi!".equals(text));
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.UsageDelta(var usage)
                    && usage.cacheReadTokens() == 60 && usage.outputTokens() == 9);
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.MessageEnd(var stopReason) && stopReason == StopReason.STOP);

            // 3. 模型列表 GET /v1beta/models（使用 Google Gemini 真实字段名 supportedGenerationMethods）
            u.contentType = "application/json";
            u.responseBody = """
                    {
                      "models": [
                        {"name": "models/gemini-2.5-pro", "supportedGenerationMethods": ["generateContent"]},
                        {"name": "models/text-embedding-004", "supportedGenerationMethods": ["embedContent"]},
                        {"name": "models/aqa", "supportedGenerationMethods": ["generateAnswer"]}
                      ]
                    }""";
            List<String> models = executor.listModels(ch);
            assertThat(models).containsExactly("gemini-2.5-pro", "text-embedding-004");

            // 4. 401 错误映射到 SdkInvocationException
            u.status = 401;
            u.responseBody = "{\"error\":{\"code\":401,\"message\":\"API key invalid\",\"status\":\"UNAUTHENTICATED\"}}";
            assertThatThrownBy(() -> executor.complete(ch, sampleRequest("gemini-2.5-pro", false), null))
                    .isInstanceOf(SdkInvocationException.class)
                    .satisfies(ex -> assertThat(((SdkInvocationException) ex).statusCode()).isEqualTo(401));
        } finally {
            executor.close();
        }
    }

    @Test
    void deepSeekSdk_readsNativeCacheHitAndReasoningContentViaOfficialOpenAiSdk() throws Exception {
        MockUpstream u = mockServer();
        DeepSeekSdkExecutor executor = new DeepSeekSdkExecutor(props);
        try {
            Channel ch = new Channel(2, "deepseek-direct", "deepseek", u.url(), "ds-key", Map.of(), 10, 1);

            // 1. 非流式（含 reasoning_content 与 prompt_cache_hit_tokens）
            u.responseBody = """
                    {
                      "id": "ds-chat-1",
                      "object": "chat.completion",
                      "created": 1700000000,
                      "model": "deepseek-reasoner",
                      "choices": [{
                        "index": 0,
                        "message": {
                          "role": "assistant",
                          "reasoning_content": "Let me analyze",
                          "content": "42"
                        },
                        "finish_reason": "stop"
                      }],
                      "usage": {
                        "prompt_tokens": 1000,
                        "completion_tokens": 55,
                        "total_tokens": 1055,
                        "prompt_cache_hit_tokens": 800,
                        "prompt_cache_miss_tokens": 200,
                        "completion_tokens_details": {"reasoning_tokens": 40}
                      }
                    }""";

            CanonicalResponse res = executor.complete(ch, sampleRequest("deepseek-reasoner", false), null);
            assertThat(u.requests.getFirst().path()).isEqualTo("/chat/completions");
            assertThat(u.requests.getFirst().headers().get("Authorization")).isEqualTo("Bearer ds-key");
            assertThat(res.content()).containsExactly(
                    new ContentPart.ReasoningPart("Let me analyze"),
                    new ContentPart.TextPart("42"));
            assertThat(res.usage().cacheReadTokens()).isEqualTo(800);
            assertThat(res.usage().inputTokens()).isEqualTo(200);
            assertThat(res.usage().outputTokens()).isEqualTo(55);
            assertThat(res.usage().reasoningTokens()).isEqualTo(40);

            // 2. 流式 SSE
            u.contentType = "text/event-stream";
            u.responseBody = """
                    data: {"id":"ds-s1","object":"chat.completion.chunk","created":1700000000,"model":"deepseek-reasoner","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"Think..."}}]}

                    data: {"id":"ds-s1","object":"chat.completion.chunk","created":1700000000,"model":"deepseek-reasoner","choices":[{"index":0,"delta":{"content":"Ok"},"finish_reason":"stop"}]}

                    data: {"id":"ds-s1","object":"chat.completion.chunk","created":1700000000,"model":"deepseek-reasoner","choices":[],"usage":{"prompt_tokens":100,"completion_tokens":12,"total_tokens":112,"prompt_cache_hit_tokens":70,"prompt_cache_miss_tokens":30}}

                    data: [DONE]

                    """;
            List<CanonicalStreamEvent> events = new ArrayList<>();
            executor.stream(ch, sampleRequest("deepseek-reasoner", true), null, events::add);
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.ReasoningDelta(String text) && "Think...".equals(text));
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.TextDelta(String text) && "Ok".equals(text));
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.UsageDelta(var usage)
                    && usage.cacheReadTokens() == 70 && usage.inputTokens() == 30);

            // 3. 模型列表 GET /models
            u.contentType = "application/json";
            u.responseBody = "{\"object\":\"list\",\"data\":[{\"id\":\"deepseek-chat\",\"object\":\"model\",\"created\":1,\"owned_by\":\"deepseek\"}]}";
            assertThat(executor.listModels(ch)).containsExactly("deepseek-chat");
            assertThat(u.requests.get(2).path()).isEqualTo("/models");
        } finally {
            executor.close();
        }
    }

    @Test
    void glmSdk_callsBigModelV4WithoutV1AndStreamsViaOfficialZaiSdk() throws Exception {
        MockUpstream u = mockServer();
        UpstreamClient upstreamClient = new UpstreamClient(props);
        GlmSdkExecutor executor = new GlmSdkExecutor(props, upstreamClient, new GlmChatAdapter(), json);
        try {
            Channel ch = new Channel(3, "zhipu-glm", "glm", u.url() + "/api/paas/v4", "zhipu-api-key", Map.of(), 10, 1);

            // 1. 非流式 BigModel v4
            u.responseBody = """
                    {
                      "id": "glm-1",
                      "created": 1700000000,
                      "model": "glm-4.5",
                      "choices": [{
                        "index": 0,
                        "finish_reason": "stop",
                        "message": {
                          "role": "assistant",
                          "reasoning_content": "GLM thought",
                          "content": "你好，智谱！"
                        }
                      }],
                      "usage": {
                        "prompt_tokens": 300,
                        "completion_tokens": 30,
                        "total_tokens": 330,
                        "prompt_tokens_details": {"cached_tokens": 120},
                        "completion_tokens_details": {"reasoning_tokens": 15}
                      }
                    }""";

            CanonicalResponse res = executor.complete(ch, sampleRequest("glm-4.5", false), null);
            assertThat(u.requests.getFirst().path()).isEqualTo("/api/paas/v4/chat/completions");
            assertThat(u.requests.getFirst().headers().get("Authorization")).isEqualTo("Bearer zhipu-api-key");
            assertThat(res.content()).containsExactly(
                    new ContentPart.ReasoningPart("GLM thought"),
                    new ContentPart.TextPart("你好，智谱！"));
            assertThat(res.usage().inputTokens()).isEqualTo(180);
            assertThat(res.usage().cacheReadTokens()).isEqualTo(120);
            assertThat(res.usage().outputTokens()).isEqualTo(30);
            assertThat(res.usage().reasoningTokens()).isEqualTo(15);

            // 2. 流式 SSE（验证 zai-sdk + OkHttp 4.12 okhttp-sse 运行时完全兼容）
            u.contentType = "text/event-stream";
            u.responseBody = """
                    data: {"id":"glm-s1","created":1700000000,"model":"glm-4.5","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"思考中"}}]}

                    data: {"id":"glm-s1","created":1700000000,"model":"glm-4.5","choices":[{"index":0,"delta":{"content":"完成"},"finish_reason":"stop"}],"usage":{"prompt_tokens":80,"completion_tokens":10,"total_tokens":90,"prompt_tokens_details":{"cached_tokens":50}}}

                    data: [DONE]

                    """;
            List<CanonicalStreamEvent> events = new ArrayList<>();
            executor.stream(ch, sampleRequest("glm-4.5", true), null, events::add);
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.ReasoningDelta(String text) && "思考中".equals(text));
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.TextDelta(String text) && "完成".equals(text));
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.UsageDelta(var usage)
                    && usage.cacheReadTokens() == 50 && usage.inputTokens() == 30);

            // 3. /models 返回 404 时给出友好中文提示且不拼 /v1/models
            u.status = 404;
            u.contentType = "application/json";
            u.responseBody = "{\"error\":{\"code\":\"404\",\"message\":\"Not Found\"}}";
            assertThatThrownBy(() -> executor.listModels(ch))
                    .isInstanceOf(SdkInvocationException.class)
                    .hasMessageContaining("BigModel v4")
                    .hasMessageContaining("/models");
            assertThat(u.requests.get(2).path()).isEqualTo("/api/paas/v4/models");
        } finally {
            executor.close();
        }
    }

    @Test
    void openAiAndAnthropicSdks_completeStreamAndExtractRetryAfter() throws Exception {
        MockUpstream oaServer = mockServer();
        MockUpstream anServer = mockServer();
        OpenAiSdkExecutor oaExec = new OpenAiSdkExecutor(props);
        AnthropicSdkExecutor anExec = new AnthropicSdkExecutor(props);
        try {
            Channel oaCh = new Channel(4, "oa", "openai", oaServer.url(), "oa-key", Map.of(), 10, 1);
            oaServer.status = 429;
            oaServer.responseHeaders = Map.of("Retry-After", "15");
            oaServer.responseBody = "{\"error\":{\"message\":\"rate limited\",\"type\":\"rate_limit_error\"}}";
            assertThatThrownBy(() -> oaExec.complete(oaCh, sampleRequest("gpt-4.1", false), null))
                    .isInstanceOf(SdkInvocationException.class)
                    .satisfies(ex -> {
                        SdkInvocationException se = (SdkInvocationException) ex;
                        assertThat(se.statusCode()).isEqualTo(429);
                        assertThat(se.retryAfter()).isEqualTo(Duration.ofSeconds(15));
                    });
            assertThat(oaServer.requests.getFirst().path()).isEqualTo("/v1/chat/completions");

            Channel anCh = new Channel(5, "an", "anthropic", anServer.url(), "ant-key", Map.of(), 10, 1);
            anServer.responseBody = """
                    {
                      "id": "msg_1",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-sonnet-4",
                      "content": [{"type": "text", "text": "Hello from Anthropic SDK"}],
                      "stop_reason": "end_turn",
                      "stop_sequence": null,
                      "usage": {"input_tokens": 12, "output_tokens": 8, "cache_read_input_tokens": 100, "cache_creation_input_tokens": 20}
                    }""";
            CanonicalResponse anRes = anExec.complete(anCh, sampleRequest("claude-sonnet-4", false), null);
            assertThat(anServer.requests.getFirst().path()).isEqualTo("/v1/messages");
            assertThat(anServer.requests.getFirst().headers().get("x-api-key")).isEqualTo("ant-key");
            assertThat(anRes.content()).containsExactly(new ContentPart.TextPart("Hello from Anthropic SDK"));
            assertThat(anRes.usage().inputTokens()).isEqualTo(12);
            assertThat(anRes.usage().outputTokens()).isEqualTo(8);
            assertThat(anRes.usage().cacheReadTokens()).isEqualTo(100);
            assertThat(anRes.usage().cacheWriteTokens()).isEqualTo(20);
        } finally {
            oaExec.close();
            anExec.close();
        }
    }

    @Test
    void openAiResponsesSdk_executesCreateStreamListModelsAndAvoidsDuplicateV1() throws Exception {
        MockUpstream u = mockServer();
        OpenAiResponsesSdkExecutor executor = new OpenAiResponsesSdkExecutor(props);
        try {
            // 验证 baseUrl 含 /v1 后缀时不会拼出 /v1/v1/responses
            Channel ch = new Channel(6, "openai-responses", "openai_responses", u.url() + "/v1", "sk-resp-key", Map.of(), 10, 1);

            // 1. 非流式 POST /v1/responses（含 reasoning、output_text、function_call 与 cached/reasoning usage）
            u.responseBody = """
                    {
                      "id": "resp_sdk_1",
                      "object": "response",
                      "created_at": 1700000000,
                      "status": "completed",
                      "model": "gpt-4.1",
                      "output": [
                        {
                          "id": "rs_1",
                          "type": "reasoning",
                          "summary": [{"type": "summary_text", "text": "Plan step"}]
                        },
                        {
                          "id": "msg_1",
                          "type": "message",
                          "role": "assistant",
                          "status": "completed",
                          "content": [{"type": "output_text", "text": "Hello Responses SDK", "annotations": []}]
                        },
                        {
                          "id": "fc_1",
                          "type": "function_call",
                          "call_id": "call_r1",
                          "name": "get_weather",
                          "arguments": "{\\"city\\":\\"Tokyo\\"}"
                        }
                      ],
                      "usage": {
                        "input_tokens": 600,
                        "input_tokens_details": {"cached_tokens": 450},
                        "output_tokens": 40,
                        "output_tokens_details": {"reasoning_tokens": 12},
                        "total_tokens": 640
                      }
                    }""";

            CanonicalResponse res = executor.complete(ch, sampleRequest("gpt-4.1", false), null);
            Captured firstReq = u.requests.getFirst();
            assertThat(firstReq.path()).isEqualTo("/v1/responses");
            assertThat(firstReq.headers().get("Authorization")).isEqualTo("Bearer sk-resp-key");
            JsonNode sent = json.readTree(firstReq.body());
            assertThat(sent.path("instructions").asString()).isEqualTo("Be brief.");
            assertThat(sent.path("max_output_tokens").asInt()).isEqualTo(128);
            assertThat(sent.path("tools").get(0).path("type").asString()).isEqualTo("function");
            assertThat(sent.path("tools").get(0).path("name").asString()).isEqualTo("get_weather");
            assertThat(sent.path("tools").get(0).has("function")).isFalse();

            assertThat(res.id()).isEqualTo("resp_sdk_1");
            assertThat(res.stopReason()).isEqualTo(StopReason.TOOL_CALLS);
            assertThat(res.content()).hasSize(3);
            assertThat(res.content().get(0)).isEqualTo(new ContentPart.ReasoningPart("Plan step"));
            assertThat(res.content().get(1)).isEqualTo(new ContentPart.TextPart("Hello Responses SDK"));
            assertThat(res.content().get(2)).isInstanceOf(ContentPart.ToolCallPart.class);
            assertThat(res.usage().inputTokens()).isEqualTo(150);
            assertThat(res.usage().cacheReadTokens()).isEqualTo(450);
            assertThat(res.usage().outputTokens()).isEqualTo(40);
            assertThat(res.usage().reasoningTokens()).isEqualTo(12);

            // 2. 流式 SSE POST /v1/responses（普通不带 /v1 的域名自动补全 /v1）
            Channel plainCh = new Channel(7, "openai-responses-plain", "openai_responses", u.url(), "sk-resp-key", Map.of(), 10, 1);
            u.contentType = "text/event-stream";
            u.responseBody = """
                    event: response.created
                    data: {"type":"response.created","sequence_number":0,"response":{"id":"resp_s1","object":"response","created_at":1700000000,"status":"in_progress","model":"gpt-4.1","output":[],"parallel_tool_calls":true,"temperature":1.0,"tool_choice":"auto","tools":[],"top_p":1.0}}

                    event: response.reasoning_summary_text.delta
                    data: {"type":"response.reasoning_summary_text.delta","sequence_number":1,"item_id":"rs_1","output_index":0,"summary_index":0,"delta":"Thinking..."}

                    event: response.output_text.delta
                    data: {"type":"response.output_text.delta","sequence_number":2,"item_id":"msg_1","output_index":1,"content_index":0,"delta":"Hi!","logprobs":[]}

                    event: response.output_item.added
                    data: {"type":"response.output_item.added","sequence_number":3,"output_index":2,"item":{"id":"fc_1","type":"function_call","call_id":"call_s1","name":"get_weather","arguments":""}}

                    event: response.function_call_arguments.delta
                    data: {"type":"response.function_call_arguments.delta","sequence_number":4,"item_id":"fc_1","output_index":2,"delta":"{\\"city\\":\\"Osaka\\"}"}

                    event: response.completed
                    data: {"type":"response.completed","sequence_number":5,"response":{"id":"resp_s1","object":"response","created_at":1700000000,"status":"completed","model":"gpt-4.1","output":[],"parallel_tool_calls":true,"temperature":1.0,"tool_choice":"auto","tools":[],"top_p":1.0,"usage":{"input_tokens":200,"input_tokens_details":{"cached_tokens":120},"output_tokens":18,"output_tokens_details":{"reasoning_tokens":6},"total_tokens":218}}}

                    """;
            List<CanonicalStreamEvent> events = new ArrayList<>();
            executor.stream(plainCh, sampleRequest("gpt-4.1", true), null, events::add);
            assertThat(u.requests.get(1).path()).isEqualTo("/v1/responses");
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.MessageStart ms && "resp_s1".equals(ms.id()));
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.ReasoningDelta(String text) && "Thinking...".equals(text));
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.TextDelta(String text) && "Hi!".equals(text));
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.ToolCallArgsDelta d && d.argumentsDelta().contains("Osaka"));
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.UsageDelta(var usage)
                    && usage.inputTokens() == 80 && usage.cacheReadTokens() == 120 && usage.reasoningTokens() == 6);
            assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.MessageEnd(var stopReason) && stopReason == StopReason.TOOL_CALLS);

            // 3. 模型列表 GET /v1/models
            u.contentType = "application/json";
            u.responseBody = "{\"object\":\"list\",\"data\":[{\"id\":\"gpt-4.1\",\"object\":\"model\",\"created\":1,\"owned_by\":\"openai\"}]}";
            assertThat(executor.listModels(ch)).containsExactly("gpt-4.1");
            assertThat(u.requests.get(2).path()).isEqualTo("/v1/models");

            // 4. 429 + Retry-After 正确映射至 SdkInvocationException
            u.status = 429;
            u.responseHeaders = Map.of("Retry-After", "20");
            u.responseBody = "{\"error\":{\"message\":\"rate limited\",\"type\":\"rate_limit_error\"}}";
            assertThatThrownBy(() -> executor.complete(ch, sampleRequest("gpt-4.1", false), null))
                    .isInstanceOf(SdkInvocationException.class)
                    .satisfies(ex -> {
                        SdkInvocationException se = (SdkInvocationException) ex;
                        assertThat(se.statusCode()).isEqualTo(429);
                        assertThat(se.retryAfter()).isEqualTo(Duration.ofSeconds(20));
                    });
        } finally {
            executor.close();
        }
    }
}
