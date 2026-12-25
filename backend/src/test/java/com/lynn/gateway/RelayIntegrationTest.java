package com.lynn.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.entity.ApiKeyEntity;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.entity.ModelEntity;
import com.lynn.gateway.entity.UserEntity;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.relay.filter.RequestBodyFilter;
import com.lynn.gateway.repository.ApiKeyRepository;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelRepository;
import com.lynn.gateway.repository.RequestLogRepository;
import com.lynn.gateway.repository.UserRepository;
import java.util.UUID;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"gateway.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                "gateway.admin-token=" + RelayIntegrationTest.ADMIN,
                "gateway.billing.async-settle=false",
                "gateway.billing.account-cache-ttl=0ms",
                "gateway.upstream.stream-response-timeout=500ms",
                "gateway.upstream.non-stream-response-timeout=1s",
                "gateway.upstream.idle-timeout=500ms"})
@Import(RelayIntegrationTest.Containers.class)
class RelayIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class Containers {
        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:16");
        }
    }

    /** 假上游：记录收到的请求，并返回预设的响应。 */
    static class Upstream {
        final HttpServer server;
        final List<String> bodies = new CopyOnWriteArrayList<>();
        final List<Map<String, String>> headers = new CopyOnWriteArrayList<>();
        volatile int status = 200;
        volatile String contentType = "text/event-stream";
        volatile String response = "";
        final Map<String, String> responseHeaders = new ConcurrentHashMap<>();
        /** GET /v1/models 返回的模型名。 */
        volatile List<String> listedModels = List.of();
        /** 返回响应头之前等多久。 */
        volatile long headerDelayMs;
        /** 发完第一个 SSE 事件后停多久再发剩下的。 */
        volatile long stallAfterFirstEventMs;
        /** 返回响应头后停多久才发正文。 */
        volatile long stallBeforeBodyMs;
        /** 声明的长度比实际发的多，模拟正文传到一半断开。 */
        volatile boolean truncateBody;

        Upstream() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            // 假上游会 sleep，用虚拟线程处理，避免互相阻塞
            server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        void handle(HttpExchange ex) throws IOException {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            headers.add(Map.of(
                    "path", ex.getRequestURI().getPath(),
                    "authorization", String.valueOf(ex.getRequestHeaders().getFirst("Authorization")),
                    "x-api-key", String.valueOf(ex.getRequestHeaders().getFirst("x-api-key"))));
            if (ex.getRequestMethod().equals("GET")) {
                String list = listedModels.stream().map(m -> "{\"id\":\"" + m + "\",\"object\":\"model\"}")
                        .collect(java.util.stream.Collectors.joining(",", "{\"object\":\"list\",\"data\":[", "]}"));
                byte[] body = (status == 200 ? list : response).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(status, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
                return;
            }
            byte[] out = response.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", contentType);
            responseHeaders.forEach((k, v) -> ex.getResponseHeaders().set(k, v));
            sleep(headerDelayMs);
            if (truncateBody || stallBeforeBodyMs > 0) {
                ex.sendResponseHeaders(status, truncateBody ? out.length + 100 : 0);
                try (OutputStream os = ex.getResponseBody()) {
                    os.flush();
                    sleep(stallBeforeBodyMs);
                    os.write(out);
                } catch (IOException ignored) {
                    // 故意没写够，或网关已超时断开
                }
                return;
            }
            if (stallAfterFirstEventMs == 0) {
                ex.sendResponseHeaders(status, out.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(out);
                }
                return;
            }
            int split = response.indexOf("\n\n") + 2;
            ex.sendResponseHeaders(status, 0);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(response.substring(0, split).getBytes(StandardCharsets.UTF_8));
                os.flush();
                sleep(stallAfterFirstEventMs);
                os.write(response.substring(split).getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // 网关已经因为超时断开了
            }
        }

        private static void sleep(long ms) {
            if (ms <= 0) return;
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }
    }

    @LocalServerPort int port;
    @Autowired UserRepository users;
    @Autowired ApiKeyRepository apiKeys;
    @Autowired ChannelRepository channels;
    @Autowired ModelRepository models;
    @Autowired RequestLogRepository requestLogs;
    @Autowired com.lynn.gateway.repository.BreakerRuleRepository breakerRules;
    @Autowired com.lynn.gateway.repository.BreakerSettingsRepository breakerSettings;
    @Autowired com.lynn.gateway.breaker.StoredBreakerSettings breakerSource;
    @Autowired org.springframework.cache.CacheManager caches;
    @Autowired JsonMapper json;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    final HttpClient client = HttpClient.newHttpClient();
    final List<Upstream> upstreams = new CopyOnWriteArrayList<>();
    static final String KEY = "sk-test-123";
    static final String ADMIN = "admin-token-for-tests";
    long userId;

    @BeforeEach
    void seed() {
        // 测试直接写库准备数据，不经过后台接口，所以先清掉上一个测试留下的缓存
        caches.getCacheNames().forEach(name -> {
            var cache = caches.getCache(name);
            if (cache != null) cache.clear();
        });
        requestLogs.deleteAll();
        channels.deleteAll();
        apiKeys.deleteAll();
        users.deleteAll();
        models.deleteAll();
        breakerRules.deleteAll();
        breakerSettings.deleteAll();
        breakerSource.reload();
        userId = users.save(new UserEntity("u")).getId();
        users.addBalance(userId, BigDecimal.TEN);
        price("gpt-x", "2", "8", "0.5", "2.5");
        price("claude-x", "3", "15", "0.3", "3.75");
        price("nobody", "1", "1", "1", "1");
        apiKeys.save(new ApiKeyEntity(userId, Hashing.sha256Hex(KEY), KEY.substring(0, 8), null, null));
    }

    @AfterEach
    void stop() {
        upstreams.forEach(u -> u.server.stop(0));
    }

    Upstream upstream() throws IOException {
        Upstream u = new Upstream();
        upstreams.add(u);
        return u;
    }

    void price(String model, String in, String out, String cacheRead, String cacheWrite) {
        ModelEntity m = models.findById(model).orElseGet(() -> new ModelEntity(model));
        m.price(new ModelPrice(model, new BigDecimal(in), new BigDecimal(out), new BigDecimal(cacheRead), new BigDecimal(cacheWrite)));
        models.save(m);
    }

    /** 渠道只能挂目录里的模型；测试直接写库时，目录里没有就先以「未定价」加进去。 */
    void ensureCatalog(String model) {
        if (!models.existsById(model)) models.save(new ModelEntity(model));
    }

    long channel(String protocol, Upstream u, String upstreamKey, String model, Map<String, String> modelMap, int priority) {
        ensureCatalog(model);
        ChannelEntity c = new ChannelEntity(upstreamKey);
        c.configure("c", protocol, u.url(), Map.of(model, modelMap.getOrDefault(model, model)), priority, 1, true);
        return channels.save(c).getId();
    }

    HttpResponse<String> post(String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    RequestLog log(HttpResponse<?> r) {
        UUID traceId = UUID.fromString(r.headers().firstValue("x-trace-id").orElseThrow());
        return requestLogs.findById(traceId).orElseThrow().toLog();
    }

    @Test
    void openaiStream_passesThroughMapsModelInjectsUsageAndTracesCachedTokens() throws Exception {
        Upstream u = upstream();
        String sse = """
                data: {"choices":[{"delta":{"content":"hi"}}],"usage":null}

                data: {"choices":[],"usage":{"prompt_tokens":1000,"completion_tokens":20,"prompt_tokens_details":{"cached_tokens":800}}}

                data: [DONE]

                """;
        u.response = sse;
        long ch = channel("openai", u, "up-key-1", "gpt-x", Map.of("gpt-x", "gpt-real"), 0);

        HttpResponse<String> r = post("/v1/chat/completions",
                "{\"model\":\"gpt-x\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "Authorization", "Bearer " + KEY);

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo(sse);
        JsonNode sent = json.readTree(u.bodies.getFirst());
        assertThat(sent.path("model").asString()).isEqualTo("gpt-real");
        assertThat(sent.path("stream_options").path("include_usage").asBoolean()).isTrue();
        assertThat(u.headers.getFirst()).containsEntry("authorization", "Bearer up-key-1")
                .containsEntry("path", "/v1/chat/completions");

        RequestLog log = log(r);
        assertThat(log.channelId()).isEqualTo(ch);
        assertThat(log.statusCode()).isEqualTo(200);
        assertThat(log.upstreamModel()).isEqualTo("gpt-real");
        assertThat(log.inputTokens()).isEqualTo(200);
        assertThat(log.cacheReadTokens()).isEqualTo(800);
        assertThat(log.outputTokens()).isEqualTo(20);
        assertThat(log.ttftMs()).isNotNull();
    }

    @Test
    void anthropicStream_readsCumulativeUsageFromStartAndDelta() throws Exception {
        Upstream u = upstream();
        u.response = """
                event: message_start
                data: {"type":"message_start","message":{"usage":{"input_tokens":5,"cache_creation_input_tokens":100,"cache_read_input_tokens":900,"output_tokens":1}}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hi"}}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":42}}

                event: message_stop
                data: {"type":"message_stop"}

                """;
        channel("anthropic", u, "up-key-a", "claude-x", Map.of(), 0);

        HttpResponse<String> r = post("/v1/messages",
                "{\"model\":\"claude-x\",\"stream\":true,\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "x-api-key", KEY, "anthropic-version", "2023-06-01");

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo(u.response);
        assertThat(u.headers.getFirst()).containsEntry("x-api-key", "up-key-a").containsEntry("path", "/v1/messages");
        RequestLog log = log(r);
        assertThat(log.inputTokens()).isEqualTo(5);
        assertThat(log.cacheWriteTokens()).isEqualTo(100);
        assertThat(log.cacheReadTokens()).isEqualTo(900);
        assertThat(log.outputTokens()).isEqualTo(42);
    }

    @Test
    void upstream5xx_failsOverToNextChannelAndRecordsBothAttempts() throws Exception {
        Upstream bad = upstream();
        bad.status = 500;
        bad.contentType = "application/json";
        bad.response = "{\"error\":\"boom\"}";
        Upstream good = upstream();
        good.contentType = "application/json";
        good.response = "{\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":3}}";
        long badId = channel("openai", bad, "k1", "gpt-x", Map.of(), 10);
        long goodId = channel("openai", good, "k2", "gpt-x", Map.of(), 0);

        HttpResponse<String> r = post("/v1/chat/completions",
                "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "Authorization", "Bearer " + KEY);

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo(good.response);
        RequestLog log = log(r);
        assertThat(log.channelId()).isEqualTo(goodId);
        assertThat(log.inputTokens()).isEqualTo(10);
        assertThat(log.attempts()).hasSize(2);
        assertThat(log.attempts().get(0).channelId()).isEqualTo(badId);
        assertThat(log.attempts().get(0).status()).isEqualTo(500);
        assertThat(log.attempts().get(1).channelId()).isEqualTo(goodId);
    }

    @Test
    void upstream4xx_isPassedThroughWithoutFailover() throws Exception {
        Upstream first = upstream();
        first.status = 400;
        first.contentType = "application/json";
        first.response = "{\"error\":{\"message\":\"bad param\"}}";
        Upstream second = upstream();
        channel("openai", first, "k1", "gpt-x", Map.of(), 10);
        channel("openai", second, "k2", "gpt-x", Map.of(), 0);

        HttpResponse<String> r = post("/v1/chat/completions",
                "{\"model\":\"gpt-x\",\"messages\":[]}", "Authorization", "Bearer " + KEY);

        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(r.body()).isEqualTo(first.response);
        assertThat(second.bodies).isEmpty();
    }

    @Test
    void sameConversationStaysOnOneChannel_differentConversationsSpread() throws Exception {
        Upstream a = upstream();
        Upstream b = upstream();
        for (Upstream u : List.of(a, b)) {
            u.contentType = "application/json";
            u.response = "{\"choices\":[]}";
        }
        channel("openai", a, "ka", "gpt-x", Map.of(), 0);
        channel("openai", b, "kb", "gpt-x", Map.of(), 0);

        Set<Object> channelsForOneConversation = ConcurrentHashMap.newKeySet();
        String turn1 = "[{\"role\":\"user\",\"content\":\"conv-A\"}]";
        String turn2 = "[{\"role\":\"user\",\"content\":\"conv-A\"},{\"role\":\"assistant\",\"content\":\"x\"},{\"role\":\"user\",\"content\":\"more\"}]";
        for (String messages : List.of(turn1, turn2, turn2)) {
            var r = post("/v1/chat/completions", "{\"model\":\"gpt-x\",\"messages\":" + messages + "}",
                    "Authorization", "Bearer " + KEY);
            channelsForOneConversation.add(log(r).channelId());
        }
        assertThat(channelsForOneConversation).hasSize(1);

        Set<Object> spread = IntStream.range(0, 30).mapToObj(i -> {
            try {
                var r = post("/v1/chat/completions",
                        "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"conv-" + i + "\"}]}",
                        "Authorization", "Bearer " + KEY);
                return log(r).channelId();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }).collect(Collectors.toSet());
        assertThat(spread).hasSize(2);
    }

    @Test
    void base64ImageBodyPassesThrough_oversizedBodyRejected() throws Exception {
        Upstream u = upstream();
        u.contentType = "application/json";
        u.response = "{\"choices\":[]}";
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        String image = "A".repeat(8 * 1024 * 1024);
        String body = "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"image_url\","
                + "\"image_url\":{\"url\":\"data:image/png;base64," + image + "\"}}]}]}";

        assertThat(post("/v1/chat/completions", body, "Authorization", "Bearer " + KEY).statusCode()).isEqualTo(200);
        assertThat(u.bodies.getFirst()).contains(image);

        String huge = body.replace(image, "A".repeat(RequestBodyFilter.MAX_BODY));
        assertThat(post("/v1/chat/completions", huge, "Authorization", "Bearer " + KEY).statusCode()).isEqualTo(413);
    }

    @Test
    void badKeyRejected_unknownModelGets503() throws Exception {
        assertThat(post("/v1/chat/completions", "{\"model\":\"gpt-x\"}", "Authorization", "Bearer nope")
                .statusCode()).isEqualTo(401);
        HttpResponse<String> r = post("/v1/messages", "{\"model\":\"nobody\",\"messages\":[]}", "x-api-key", KEY);
        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(r.body()).contains("\"type\":\"error\"");
        assertThat(log(r).statusCode()).isEqualTo(503);
    }

    HttpResponse<String> admin(String method, String path, String body, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) b.header("Authorization", "Bearer " + token);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> admin(String method, String path, String body) throws Exception {
        HttpResponse<String> r = admin(method, path, body, ADMIN);
        assertThat(r.statusCode()).as(method + " " + path + " -> " + r.body()).isLessThan(300);
        return r;
    }

    BigDecimal balance(long id) {
        return users.findById(id).orElseThrow().toAccount().balance();
    }

    @Test
    void billing_chargesUsageWithCachePricesTimesChannelMultiplier() throws Exception {
        Upstream u = upstream();
        u.response = """
                data: {"type":"message_start","message":{"usage":{"input_tokens":5,"cache_creation_input_tokens":100,"cache_read_input_tokens":900,"output_tokens":1}}}

                data: {"type":"message_delta","delta":{},"usage":{"output_tokens":42}}

                """;
        ChannelEntity ch = new ChannelEntity("k");
        ch.configure("anthropic-1.5x", "anthropic", u.url(), null, Map.of("claude-x", "claude-x"),
                0, 1, new BigDecimal("1.5"), true);
        channels.save(ch);

        HttpResponse<String> r = post("/v1/messages",
                "{\"model\":\"claude-x\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "x-api-key", KEY);

        // 期望费用：(5*3 + 42*15 + 900*0.3 + 100*3.75) / 1M * 1.5 = 0.001935
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(log(r).cost()).isEqualByComparingTo("0.001935");
        assertThat(balance(userId)).isEqualByComparingTo("9.998065");
    }

    @Test
    void noBalance_rejectedWith402BeforeReachingUpstream() throws Exception {
        users.addBalance(userId, BigDecimal.TEN.negate());
        Upstream u = upstream();
        channel("openai", u, "k", "gpt-x", Map.of(), 0);

        HttpResponse<String> r = post("/v1/chat/completions", "{\"model\":\"gpt-x\",\"messages\":[]}",
                "Authorization", "Bearer " + KEY);

        assertThat(r.statusCode()).isEqualTo(402);
        assertThat(r.body()).contains("insufficient_quota");
        assertThat(u.bodies).isEmpty();
        assertThat(log(r).statusCode()).isEqualTo(402);
    }

    @Test
    void unpricedModel_rejectedBeforeReachingUpstream() throws Exception {
        Upstream u = upstream();
        channel("openai", u, "k", "gpt-free", Map.of(), 0);

        HttpResponse<String> r = post("/v1/chat/completions", "{\"model\":\"gpt-free\",\"messages\":[]}",
                "Authorization", "Bearer " + KEY);

        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(r.body()).contains("no price");
        assertThat(u.bodies).isEmpty();
    }

    @Test
    void admin_rejectsMissingOrWrongToken() throws Exception {
        assertThat(admin("GET", "/admin/channels", null, null).statusCode()).isEqualTo(401);
        assertThat(admin("GET", "/admin/channels", null, "wrong-token-xxxxxxxx").statusCode()).isEqualTo(401);
    }

    @Test
    void admin_validatesChannelInput() throws Exception {
        HttpResponse<String> r = admin("POST", "/admin/channels",
                "{\"name\":\"c\",\"protocol\":\"unknown\",\"baseUrl\":\"http://x\",\"apiKey\":\"k\",\"deployments\":[{\"model\":\"gpt-x\"}]}", ADMIN);
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(r.body()).contains("protocol must be one of [anthropic, deepseek, gemini, glm, openai, openai_responses]");
    }

    @Test
    void admin_setsUpEverythingAndTheNewKeyRelaysAndShowsInTraces() throws Exception {
        Upstream u = upstream();
        u.contentType = "application/json";
        u.response = "{\"choices\":[],\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":10,\"prompt_tokens_details\":{\"cached_tokens\":600}}}";

        long newUser = json.readTree(admin("POST", "/admin/users", "{\"name\":\"alice\"}").body()).path("id").asLong();
        assertThat(json.readTree(admin("POST", "/admin/users/" + newUser + "/topup", "{\"amount\":5}").body())
                .path("balance").decimalValue()).isEqualByComparingTo("5");
        String key = json.readTree(admin("POST", "/admin/users/" + newUser + "/keys", "{\"name\":\"laptop\"}").body())
                .path("key").asString();
        admin("PUT", "/admin/models", "{\"name\":\"team/gpt\",\"inputPrice\":1,\"outputPrice\":4,\"cacheReadPrice\":0.1,\"cacheWritePrice\":1}");
        long ch = json.readTree(admin("POST", "/admin/channels", """
                {"name":"main","protocol":"openai","baseUrl":"%s/","apiKey":"upstream-secret",
                 "deployments":[{"model":"team/gpt","upstreamModel":"gpt-real"}]}""".formatted(u.url())).body()).path("id").asLong();

        String channelList = admin("GET", "/admin/channels", null).body();
        assertThat(channelList).doesNotContain("upstream-secret").contains("gpt-real");
        assertThat(admin("GET", "/admin/users/" + newUser + "/keys", null).body())
                .contains(key.substring(0, 8)).doesNotContain(key);

        HttpResponse<String> r = post("/v1/chat/completions",
                "{\"model\":\"team/gpt\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", "Authorization", "Bearer " + key);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(u.headers.getFirst()).containsEntry("authorization", "Bearer upstream-secret");

        JsonNode logs = json.readTree(admin("GET", "/admin/logs?userId=" + newUser, null).body()).path("items");
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).path("channelId").asLong()).isEqualTo(ch);
        assertThat(logs.get(0).path("attempts").get(0).path("status").asInt()).isEqualTo(200);
        // 400*1 + 10*4 + 600*0.1 = 500，单位为每百万 token
        assertThat(logs.get(0).path("cost").decimalValue()).isEqualByComparingTo("0.0005");

        JsonNode stats = json.readTree(admin("GET", "/admin/stats?hours=1", null).body());
        assertThat(stats.get(0).path("cacheHitRate").decimalValue()).isEqualByComparingTo("0.6");

        admin("DELETE", "/admin/keys/" + json.readTree(admin("GET", "/admin/users/" + newUser + "/keys", null).body())
                .get(0).path("id").asLong(), null);
        assertThat(post("/v1/chat/completions", "{\"model\":\"team/gpt\",\"messages\":[]}", "Authorization", "Bearer " + key)
                .statusCode()).isEqualTo(401);
    }

    /** 回归：trace 的主键由网关生成，isNew() 曾经恒为 true，导致 Spring Data 的删除被静默跳过。 */
    @Test
    void storedTracesCanBeDeleted() throws Exception {
        Upstream u = upstream();
        u.contentType = "application/json";
        u.response = "{\"choices\":[]}";
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        log(post("/v1/chat/completions", "{\"model\":\"gpt-x\",\"messages\":[]}", "Authorization", "Bearer " + KEY));

        requestLogs.deleteAll();

        assertThat(requestLogs.count()).isZero();
    }

    HttpResponse<String> chat(String content) throws Exception {
        return post("/v1/chat/completions",
                "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"" + content + "\"}]}",
                "Authorization", "Bearer " + KEY);
    }

    Upstream jsonUpstream(int status, String body) throws IOException {
        Upstream u = upstream();
        u.status = status;
        u.contentType = "application/json";
        u.response = body;
        return u;
    }

    @Test
    void upstreamAuthFailure_failsOverAndSkipsTheChannelUntilAdminResetsIt() throws Exception {
        Upstream broken = jsonUpstream(401, "{\"error\":{\"message\":\"invalid api key\"}}");
        Upstream healthy = jsonUpstream(200, "{\"choices\":[]}");
        long brokenId = channel("openai", broken, "bad-key", "gpt-x", Map.of(), 10);
        long healthyId = channel("openai", healthy, "k", "gpt-x", Map.of(), 0);

        // 第一次：401 不再原样返回给调用方，而是切到下一个渠道
        HttpResponse<String> first = chat("hi");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(log(first).channelId()).isEqualTo(healthyId);
        assertThat(broken.bodies).hasSize(1);

        // 第二次：坏渠道熔断中，直接跳过，不再请求它
        HttpResponse<String> second = chat("hi again");
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(broken.bodies).hasSize(1);
        RequestLog log = log(second);
        assertThat(log.attempts().getFirst().channelId()).isEqualTo(brokenId);
        assertThat(log.attempts().getFirst().status()).isEqualTo(-1);
        assertThat(log.attempts().getFirst().error()).contains("上游鉴权失败");

        JsonNode health = json.readTree(admin("GET", "/admin/channels/health", null).body());
        JsonNode brokenHealth = health.valueStream().filter(h -> h.path("channelId").asLong() == brokenId).findFirst().orElseThrow();
        assertThat(brokenHealth.path("state").asString()).isEqualTo("OPEN");
        assertThat(brokenHealth.path("reason").asString()).contains("401");

        // 管理员修好后手动恢复，下一次请求又会先试它
        admin("POST", "/admin/channels/" + brokenId + "/reset-breaker", null);
        chat("after reset");
        assertThat(broken.bodies).hasSize(2);
    }

    @Test
    void quotaExhaustedOn400_failsOverInsteadOfReturningTheError() throws Exception {
        Upstream empty = upstream();
        empty.status = 400;
        empty.contentType = "application/json";
        empty.response = "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"Your credit balance is too low to access the Anthropic API.\"}}";
        Upstream healthy = upstream();
        healthy.contentType = "application/json";
        healthy.response = "{\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}";
        channel("anthropic", empty, "k1", "claude-x", Map.of(), 10);
        long healthyId = channel("anthropic", healthy, "k2", "claude-x", Map.of(), 0);

        HttpResponse<String> r = post("/v1/messages",
                "{\"model\":\"claude-x\",\"max_tokens\":5,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "x-api-key", KEY);

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(log(r).channelId()).isEqualTo(healthyId);
    }

    @Test
    void retryAfter_coolsTheChannelDownForThatLong() throws Exception {
        Upstream limited = jsonUpstream(429, "{\"error\":{\"message\":\"rate limited\"}}");
        limited.responseHeaders.put("Retry-After", "1");
        Upstream healthy = jsonUpstream(200, "{\"choices\":[]}");
        channel("openai", limited, "k1", "gpt-x", Map.of(), 10);
        channel("openai", healthy, "k2", "gpt-x", Map.of(), 0);

        chat("a");
        chat("b");
        assertThat(limited.bodies).hasSize(1);

        Thread.sleep(1200);
        limited.status = 200;
        limited.response = "{\"choices\":[]}";
        chat("c");
        assertThat(limited.bodies).hasSize(2);
    }

    @Test
    void allChannelsOpen_returns503WithoutCallingUpstream() throws Exception {
        Upstream broken = jsonUpstream(401, "{}");
        channel("openai", broken, "bad", "gpt-x", Map.of(), 0);

        assertThat(chat("a").statusCode()).isEqualTo(502);
        HttpResponse<String> r = chat("b");

        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(r.body()).contains("upstream_unavailable");
        assertThat(broken.bodies).hasSize(1);
    }

    @Test
    void slowResponseHeaders_timeOutAndFailOverToTheNextChannel() throws Exception {
        Upstream slow = jsonUpstream(200, "{\"choices\":[]}");
        slow.headerDelayMs = 3000;
        Upstream fast = jsonUpstream(200, "{\"choices\":[]}");
        long slowId = channel("openai", slow, "k1", "gpt-x", Map.of(), 10);
        long fastId = channel("openai", fast, "k2", "gpt-x", Map.of(), 0);

        long start = System.nanoTime();
        HttpResponse<String> r = chat("hi");
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertThat(r.statusCode()).isEqualTo(200);
        // 非流式等响应头的超时是 1s，不应该等满上游的 3s
        assertThat(ms).isLessThan(2500);
        RequestLog log = log(r);
        assertThat(log.channelId()).isEqualTo(fastId);
        assertThat(log.attempts().getFirst().channelId()).isEqualTo(slowId);
        assertThat(log.attempts().getFirst().status()).isZero();
        assertThat(log.attempts().getFirst().error()).contains("HttpTimeoutException");
    }

    @Test
    void stalledStream_isCutAfterTheIdleTimeoutAndRecorded() throws Exception {
        Upstream stalling = upstream();
        stalling.response = """
                data: {"choices":[{"delta":{"content":"hel"}}]}

                data: {"choices":[{"delta":{"content":"lo"}}]}

                data: [DONE]

                """;
        stalling.stallAfterFirstEventMs = 5000;
        channel("openai", stalling, "k", "gpt-x", Map.of(), 0);

        long start = System.nanoTime();
        HttpResponse<String> r = post("/v1/chat/completions",
                "{\"model\":\"gpt-x\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "Authorization", "Bearer " + KEY);
        long ms = (System.nanoTime() - start) / 1_000_000;

        // 调用方收到了第一段，之后连接在空闲超时（500ms）后被断开，而不是等满 5s
        assertThat(r.body()).contains("hel").doesNotContain("[DONE]");
        assertThat(ms).isLessThan(3000);
        assertThat(log(r).error()).contains("no data from upstream");
    }

    @Test
    void pricesAreCached_directDbChangesWaitForEviction_adminChangesApplyAtOnce() throws Exception {
        Upstream u = jsonUpstream(200, "{\"choices\":[],\"usage\":{\"prompt_tokens\":1000000,\"completion_tokens\":0}}");
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        // gpt-x 输入价 2 美元 / 百万 token
        assertThat(log(chat("a")).cost()).isEqualByComparingTo("2");

        // 绕过后台直接改库：缓存还在，继续按旧价格计费
        price("gpt-x", "5", "8", "0.5", "2.5");
        assertThat(log(chat("b")).cost()).isEqualByComparingTo("2");

        // 通过后台改价：提交后清缓存，下一次就按新价格
        admin("PUT", "/admin/models", "{\"name\":\"gpt-x\",\"inputPrice\":7,\"outputPrice\":8,\"cacheReadPrice\":0.5,\"cacheWritePrice\":2.5}");
        assertThat(log(chat("c")).cost()).isEqualByComparingTo("7");
    }

    @Test
    void disablingAChannelInAdminTakesEffectOnTheNextRequest() throws Exception {
        Upstream u = jsonUpstream(200, "{\"choices\":[]}");
        long id = channel("openai", u, "k", "gpt-x", Map.of(), 0);
        assertThat(chat("a").statusCode()).isEqualTo(200);

        admin("PUT", "/admin/channels/" + id, """
                {"name":"c","protocol":"openai","baseUrl":"%s","deployments":[{"model":"gpt-x"}],"enabled":false}""".formatted(u.url()));

        assertThat(chat("b").statusCode()).isEqualTo(503);
        assertThat(u.bodies).hasSize(1);
    }

    @Test
    void perKeyRateLimitConfiguredInAdmin() throws Exception {
        Upstream u = jsonUpstream(200, "{\"choices\":[]}");
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        String key = json.readTree(admin("POST", "/admin/users/" + userId + "/keys", "{\"name\":\"limited\",\"rpmLimit\":2}").body())
                .path("key").asString();
        long keyId = json.readTree(admin("GET", "/admin/users/" + userId + "/keys", null).body()).valueStream()
                .filter(k -> "limited".equals(k.path("name").asString())).findFirst().orElseThrow().path("id").asLong();
        String body = "{\"model\":\"gpt-x\",\"messages\":[]}";

        assertThat(post("/v1/chat/completions", body, "Authorization", "Bearer " + key).statusCode()).isEqualTo(200);
        assertThat(post("/v1/chat/completions", body, "Authorization", "Bearer " + key).statusCode()).isEqualTo(200);
        HttpResponse<String> limited = post("/v1/chat/completions", body, "Authorization", "Bearer " + key);

        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(limited.body()).contains("rate_limit_error").contains("2 requests per minute");
        assertThat(Long.parseLong(limited.headers().firstValue("Retry-After").orElseThrow())).isBetween(1L, 60L);
        assertThat(log(limited).statusCode()).isEqualTo(429);
        assertThat(u.bodies).hasSize(2);
        // 别的 Key 不受影响
        assertThat(chat("other key").statusCode()).isEqualTo(200);

        // 后台调高上限，立即生效
        admin("PUT", "/admin/keys/" + keyId, "{\"name\":\"limited\",\"rpmLimit\":10}");
        assertThat(post("/v1/chat/completions", body, "Authorization", "Bearer " + key).statusCode()).isEqualTo(200);
        assertThat(admin("GET", "/admin/users/" + userId + "/keys", null).body()).contains("\"rpmLimit\":10");
    }

    @Test
    void rateLimitMustBePositive() throws Exception {
        HttpResponse<String> r = admin("POST", "/admin/users/" + userId + "/keys", "{\"name\":\"x\",\"rpmLimit\":0}", ADMIN);
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(r.body()).contains("rpmLimit");
    }

    @Test
    void traceCanBeLookedUpByTheTraceIdHeaderTheClientGot() throws Exception {
        Upstream u = jsonUpstream(200, "{\"choices\":[]}");
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        chat("first");
        HttpResponse<String> target = chat("second");
        chat("third");
        String traceId = target.headers().firstValue("x-trace-id").orElseThrow();
        log(target);

        JsonNode found = json.readTree(admin("GET", "/admin/logs?traceId=" + traceId, null).body()).path("items");

        assertThat(found).hasSize(1);
        assertThat(found.get(0).path("traceId").asString()).isEqualTo(traceId);
    }

    @Test
    void malformedTraceIdIsA400WithAReadableMessage() throws Exception {
        HttpResponse<String> r = admin("GET", "/admin/logs?traceId=not-a-uuid", null, ADMIN);
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(r.body()).contains("traceId has an invalid format");
    }

    String newKey(String name) throws Exception {
        return json.readTree(admin("POST", "/admin/users/" + userId + "/keys", "{\"name\":\"" + name + "\"}").body())
                .path("key").asString();
    }

    HttpResponse<String> chatWith(String key, String model) throws Exception {
        return post("/v1/chat/completions", "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}",
                "Authorization", "Bearer " + key);
    }

    @Test
    void logsCanBeFilteredByKeyStatusAndTimeRange() throws Exception {
        Upstream u = jsonUpstream(200, "{\"choices\":[]}");
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        String a = newKey("a");
        String b = newKey("b");
        log(chatWith(a, "gpt-x"));
        log(chatWith(a, "gpt-x"));
        log(chatWith(b, "nobody"));
        long keyA = log(chatWith(a, "gpt-x")).apiKeyId();

        JsonNode byKey = json.readTree(admin("GET", "/admin/logs?apiKeyId=" + keyA, null).body());
        assertThat(byKey.path("total").asLong()).isEqualTo(3);
        assertThat(byKey.path("items")).hasSize(3);
        JsonNode page2 = json.readTree(admin("GET", "/admin/logs?apiKeyId=" + keyA + "&page=2&size=2", null).body());
        assertThat(page2.path("total").asLong()).isEqualTo(3);
        assertThat(page2.path("page").asInt()).isEqualTo(2);
        assertThat(page2.path("size").asInt()).isEqualTo(2);
        assertThat(page2.path("items")).hasSize(1);
        JsonNode errors = json.readTree(admin("GET", "/admin/logs?status=error", null).body()).path("items");
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).path("statusCode").asInt()).isEqualTo(503);
        assertThat(json.readTree(admin("GET", "/admin/logs?status=503", null).body()).path("items")).hasSize(1);
        assertThat(json.readTree(admin("GET", "/admin/logs?status=ok&apiKeyId=" + keyA, null).body()).path("items")).hasSize(3);
        String future = java.time.OffsetDateTime.now().plusHours(1).toString().replace("+", "%2B");
        assertThat(json.readTree(admin("GET", "/admin/logs?from=" + future, null).body()).path("items")).isEmpty();
        assertThat(json.readTree(admin("GET", "/admin/logs?to=" + future, null).body()).path("items")).hasSize(4);
        assertThat(admin("GET", "/admin/logs?status=bad", null, ADMIN).statusCode()).isEqualTo(400);
    }

    @Test
    void lookupsListNamesForDropdowns() throws Exception {
        Upstream u = jsonUpstream(200, "{}");
        long ch = channel("openai", u, "k", "only-in-channel", Map.of(), 0);
        newKey("laptop");

        JsonNode l = json.readTree(admin("GET", "/admin/lookups", null).body());

        assertThat(l.path("users").get(0).path("name").asString()).isEqualTo("u");
        assertThat(l.path("channels").get(0).path("id").asLong()).isEqualTo(ch);
        assertThat(l.path("keys").valueStream().filter(k -> "laptop".equals(k.path("name").asString())).findFirst()
                .orElseThrow().path("userId").asLong()).isEqualTo(userId);
        // 有价格的模型和渠道里配置的模型都在
        assertThat(l.path("models").toString()).contains("gpt-x", "claude-x", "only-in-channel");
    }

    @Test
    void seriesAndBreakdownAggregateByModelInTheRequestedTimeZone() throws Exception {
        Upstream u = jsonUpstream(200, "{\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10,\"prompt_tokens_details\":{\"cached_tokens\":60}}}");
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        channel("openai", u, "k", "gpt-y", Map.of(), 0);
        price("gpt-y", "1", "1", "1", "1");
        for (int i = 0; i < 3; i++) log(chatWith(KEY, "gpt-x"));
        log(chatWith(KEY, "gpt-y"));

        JsonNode series = json.readTree(admin("GET", "/admin/stats/series?hours=24&bucket=hour&zone=Asia/Shanghai&groupBy=model", null).body());
        long total = series.valueStream().mapToLong(p -> p.path("requests").asLong()).sum();
        assertThat(total).isEqualTo(4);
        assertThat(series.valueStream().map(p -> p.path("group").asString()).distinct().toList())
                .containsExactlyInAnyOrder("gpt-x", "gpt-y");
        // 桶按上海时间切分：桶的小时数等于上海当前的小时（或上一小时，跨整点时）
        int shanghaiHour = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Shanghai")).getHour();
        int bucketHour = Integer.parseInt(series.get(0).path("bucket").asString().substring(11, 13));
        assertThat(bucketHour).isIn(shanghaiHour, (shanghaiHour + 23) % 24);

        JsonNode breakdown = json.readTree(admin("GET", "/admin/stats/breakdown?hours=24&groupBy=model", null).body());
        // 花费高的在前：gpt-x 3 次比 gpt-y 1 次贵
        assertThat(breakdown.get(0).path("group").asString()).isEqualTo("gpt-x");
        assertThat(breakdown.get(0).path("requests").asLong()).isEqualTo(3);
        assertThat(breakdown.get(0).path("cacheHitRate").decimalValue()).isEqualByComparingTo("0.6");

        assertThat(admin("GET", "/admin/stats/series?groupBy=drop%20table", null, ADMIN).statusCode()).isEqualTo(400);
        assertThat(admin("GET", "/admin/stats/series?zone=Mars/Base", null, ADMIN).statusCode()).isEqualTo(400);
        assertThat(admin("GET", "/admin/stats/breakdown?groupBy=none", null, ADMIN).statusCode()).isEqualTo(400);
    }

    @Test
    void keysOverviewShowsOwnerLastUseAndDailyUsage() throws Exception {
        Upstream u = jsonUpstream(200, "{\"choices\":[],\"usage\":{\"prompt_tokens\":1000000,\"completion_tokens\":0}}");
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        String used = newKey("used-key");
        newKey("idle-key");
        log(chatWith(used, "gpt-x"));
        log(chatWith(used, "gpt-x"));

        JsonNode keys = json.readTree(admin("GET", "/admin/keys", null).body());
        JsonNode usedRow = keys.valueStream().filter(k -> "used-key".equals(k.path("name").asString())).findFirst().orElseThrow();
        JsonNode idleRow = keys.valueStream().filter(k -> "idle-key".equals(k.path("name").asString())).findFirst().orElseThrow();
        assertThat(usedRow.path("userName").asString()).isEqualTo("u");
        assertThat(usedRow.path("requests24h").asLong()).isEqualTo(2);
        assertThat(usedRow.path("cost24h").decimalValue()).isEqualByComparingTo("4");
        assertThat(usedRow.path("lastUsedAt").isNull()).isFalse();
        assertThat(idleRow.path("lastUsedAt").isNull()).isTrue();

        assertThat(json.readTree(admin("GET", "/admin/keys?q=IDLE", null).body())).hasSize(1);
        assertThat(json.readTree(admin("GET", "/admin/keys?userId=" + userId, null).body())).hasSize(3);
    }

    @Test
    void channelTestSendsAProbeAndLeavesNoTraceOrBreakerState() throws Exception {
        Upstream good = jsonUpstream(200, "{\"choices\":[{\"message\":{\"content\":\"pong\"}}]}");
        Upstream bad = jsonUpstream(401, "{\"error\":{\"message\":\"invalid key\"}}");
        long goodId = channel("openai", good, "k1", "gpt-x", Map.of("gpt-x", "gpt-real"), 0);
        long badId = channel("anthropic", bad, "k2", "claude-x", Map.of(), 0);

        JsonNode ok = json.readTree(admin("POST", "/admin/channels/" + goodId + "/test", "{}").body());
        assertThat(ok.path("ok").asBoolean()).isTrue();
        assertThat(ok.path("upstreamModel").asString()).isEqualTo("gpt-real");
        assertThat(ok.path("message").asString()).contains("pong");
        assertThat(json.readTree(good.bodies.getFirst()).path("model").asString()).isEqualTo("gpt-real");
        assertThat(good.headers.getFirst()).containsEntry("authorization", "Bearer k1");

        JsonNode fail = json.readTree(admin("POST", "/admin/channels/" + badId + "/test", "{\"model\":\"claude-x\"}").body());
        assertThat(fail.path("ok").asBoolean()).isFalse();
        assertThat(fail.path("status").asInt()).isEqualTo(401);
        assertThat(json.readTree(bad.bodies.getFirst()).path("max_tokens").asInt()).isEqualTo(1);

        assertThat(requestLogs.count()).isZero();
        assertThat(admin("GET", "/admin/channels/health", null).body()).doesNotContain("OPEN");
        assertThat(admin("POST", "/admin/channels/" + goodId + "/test", "{\"model\":\"not-served\"}", ADMIN).statusCode()).isEqualTo(400);
    }

    @Test
    void aliasesResolveToTheUnifiedModelForRoutingBillingAndTraces() throws Exception {
        admin("PUT", "/admin/models", """
                {"name":"claude-x","inputPrice":3,"outputPrice":15,"cacheReadPrice":0.3,"cacheWritePrice":3.75,
                 "aliases":["claude-x-latest","cx"]}""");
        Upstream u = jsonUpstream(200, "{\"usage\":{\"input_tokens\":1000000,\"output_tokens\":0}}");
        channel("anthropic", u, "k", "claude-x", Map.of("claude-x", "claude-real-2026"), 0);

        HttpResponse<String> r = post("/v1/messages", "{\"model\":\"cx\",\"max_tokens\":5,\"messages\":[]}", "x-api-key", KEY);

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(json.readTree(u.bodies.getFirst()).path("model").asString()).isEqualTo("claude-real-2026");
        RequestLog log = log(r);
        assertThat(log.model()).isEqualTo("claude-x");
        assertThat(log.requestedModel()).isEqualTo("cx");
        // 按统一名 claude-x 的价格计费：1M 输入 × 3 美元
        assertThat(log.cost()).isEqualByComparingTo("3");
        // 直接用统一名请求时不记录 requestedModel
        assertThat(log(post("/v1/messages", "{\"model\":\"claude-x\",\"max_tokens\":5,\"messages\":[]}", "x-api-key", KEY))
                .requestedModel()).isNull();

        // 对外模型列表只列统一名
        String listed = getModels().body();
        assertThat(listed).contains("\"claude-x\"").doesNotContain("cx\"").doesNotContain("claude-real");
    }

    @Test
    void unknownModelIsA404WithoutCallingAnyUpstream() throws Exception {
        Upstream u = jsonUpstream(200, "{}");
        channel("openai", u, "k", "gpt-x", Map.of(), 0);

        HttpResponse<String> r = chatWith(KEY, "gpt-typo");

        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.body()).contains("model_not_found");
        assertThat(u.bodies).isEmpty();
        assertThat(log(r).statusCode()).isEqualTo(404);
    }

    @Test
    void aliasesMustBeUniqueAndNotClashWithModelNames() throws Exception {
        admin("PUT", "/admin/models", "{\"name\":\"m-one\",\"aliases\":[\"one\"]}");
        assertThat(admin("PUT", "/admin/models", "{\"name\":\"m-two\",\"aliases\":[\"one\"]}", ADMIN).body())
                .contains("already belongs to model m-one");
        assertThat(admin("PUT", "/admin/models", "{\"name\":\"m-two\",\"aliases\":[\"gpt-x\"]}", ADMIN).body())
                .contains("already a model name");
        assertThat(admin("PUT", "/admin/models", "{\"name\":\"m-two\",\"inputPrice\":1}", ADMIN).body())
                .contains("all four prices");
        // 别名可以从一个模型挪到另一个：先从原模型上去掉
        admin("PUT", "/admin/models", "{\"name\":\"m-one\",\"aliases\":[]}");
        admin("PUT", "/admin/models", "{\"name\":\"m-two\",\"aliases\":[\"one\"]}");
    }

    @Test
    void channelsCanOnlyServeCatalogModels_andServedModelsCannotBeDeleted() throws Exception {
        Upstream u = jsonUpstream(200, "{}");
        HttpResponse<String> notInCatalog = admin("POST", "/admin/channels", """
                {"name":"c","protocol":"openai","baseUrl":"%s","apiKey":"k","deployments":[{"model":"made-up"}]}"""
                .formatted(u.url()), ADMIN);
        assertThat(notInCatalog.statusCode()).isEqualTo(400);
        assertThat(notInCatalog.body()).contains("not in the model catalog");

        long ch = json.readTree(admin("POST", "/admin/channels", """
                {"name":"main","protocol":"openai","baseUrl":"%s","apiKey":"k",
                 "deployments":[{"model":"gpt-x","upstreamModel":"gpt-x-2026-01"},{"model":"nobody"}]}""".formatted(u.url())).body())
                .path("id").asLong();

        JsonNode catalog = json.readTree(admin("GET", "/admin/models", null).body());
        JsonNode gptX = catalog.valueStream().filter(m -> "gpt-x".equals(m.path("name").asString())).findFirst().orElseThrow();
        assertThat(gptX.path("deployments").get(0).path("channelName").asString()).isEqualTo("main");
        assertThat(gptX.path("deployments").get(0).path("upstreamModel").asString()).isEqualTo("gpt-x-2026-01");
        JsonNode nobody = catalog.valueStream().filter(m -> "nobody".equals(m.path("name").asString())).findFirst().orElseThrow();
        assertThat(nobody.path("deployments").get(0).path("upstreamModel").asString()).isEqualTo("nobody");

        HttpResponse<String> blocked = admin("DELETE", "/admin/models?name=gpt-x", null, ADMIN);
        assertThat(blocked.statusCode()).isEqualTo(409);
        assertThat(blocked.body()).contains("main");

        admin("PUT", "/admin/channels/" + ch, """
                {"name":"main","protocol":"openai","baseUrl":"%s","deployments":[{"model":"nobody"}]}""".formatted(u.url()));
        admin("DELETE", "/admin/models?name=gpt-x", null);
        assertThat(models.existsById("gpt-x")).isFalse();
    }

    @Test
    void upstreamModelListCanBeFetchedForNewAndExistingChannels() throws Exception {
        Upstream u = jsonUpstream(200, "{}");
        u.listedModels = List.of("gpt-b", "gpt-a", "gpt-a");

        JsonNode fresh = json.readTree(admin("POST", "/admin/channels/upstream-models",
                "{\"protocol\":\"openai\",\"baseUrl\":\"%s/\",\"apiKey\":\"new-key\"}".formatted(u.url())).body());
        assertThat(fresh.path("models").toString()).isEqualTo("[\"gpt-a\",\"gpt-b\"]");
        assertThat(u.headers.getFirst()).containsEntry("authorization", "Bearer new-key").containsEntry("path", "/v1/models");

        // 编辑已有渠道时不用再填 Key，用库里存的
        long ch = channel("anthropic", u, "stored-key", "claude-x", Map.of(), 0);
        admin("POST", "/admin/channels/upstream-models", "{\"channelId\":" + ch + "}");
        assertThat(u.headers.getLast()).containsEntry("x-api-key", "stored-key");

        u.status = 401;
        u.response = "{\"error\":\"bad key\"}";
        HttpResponse<String> failed = admin("POST", "/admin/channels/upstream-models", "{\"channelId\":" + ch + "}", ADMIN);
        assertThat(failed.statusCode()).isEqualTo(502);
        assertThat(failed.body()).contains("HTTP 401").contains("bad key");
    }

    HttpResponse<String> getModels() throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/models"))
                .header("Authorization", "Bearer " + KEY).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void summaryComparesWithThePreviousPeriod() throws Exception {
        Upstream u = jsonUpstream(200, "{\"choices\":[],\"usage\":{\"prompt_tokens\":1000000,\"completion_tokens\":0}}");
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        log(chatWith(KEY, "gpt-x"));
        log(chatWith(KEY, "gpt-x"));
        log(chatWith(KEY, "nobody"));
        // 把其中一条挪到 30 小时前：落在「上一个 24 小时」里
        requestLogs.findAll().stream().filter(l -> "nobody".equals(l.toLog().model())).findFirst().ifPresent(l ->
                jdbcTemplateUpdate("update request_logs set created_at = now() - interval '30 hours' where trace_id = '"
                        + l.getId() + "'"));

        JsonNode s = json.readTree(admin("GET", "/admin/stats/summary?hours=24", null).body());

        assertThat(s.path("current").path("requests").asLong()).isEqualTo(2);
        assertThat(s.path("current").path("cost").decimalValue()).isEqualByComparingTo("4");
        assertThat(s.path("previous").path("requests").asLong()).isEqualTo(1);
        assertThat(s.path("previous").path("errors").asLong()).isEqualTo(1);
    }

    @Test
    void disabledKeyCanBeEnabledAgain() throws Exception {
        Upstream u = jsonUpstream(200, "{\"choices\":[]}");
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        String key = newKey("toggle");
        long id = json.readTree(admin("GET", "/admin/keys?q=toggle", null).body()).get(0).path("id").asLong();

        admin("PUT", "/admin/keys/" + id, "{\"name\":\"toggle\",\"enabled\":false}");
        assertThat(chatWith(key, "gpt-x").statusCode()).isEqualTo(401);
        admin("PUT", "/admin/keys/" + id, "{\"name\":\"toggle\",\"enabled\":true}");
        assertThat(chatWith(key, "gpt-x").statusCode()).isEqualTo(200);
    }

    @Autowired jakarta.persistence.EntityManagerFactory emf;

    /** 测试里直接改库时间戳用，绕过实体只读字段。 */
    void jdbcTemplateUpdate(String sql) {
        var em = emf.createEntityManager();
        em.getTransaction().begin();
        em.createNativeQuery(sql).executeUpdate();
        em.getTransaction().commit();
        em.close();
    }

    JsonNode channelHealth(long channelId) throws Exception {
        return json.readTree(admin("GET", "/admin/channels/health", null).body()).valueStream()
                .filter(h -> h.path("channelId").asLong() == channelId).findFirst().orElseThrow();
    }

    @Test
    void breakerRuleAddedInAdmin_tripsOnKeywordAndFailsOver() throws Exception {
        Upstream busy = jsonUpstream(400, "{\"error\":{\"message\":\"Engine is overloaded, try later\"}}");
        Upstream healthy = jsonUpstream(200, "{\"choices\":[]}");
        long busyId = channel("openai", busy, "k1", "gpt-x", Map.of(), 10);
        long healthyId = channel("openai", healthy, "k2", "gpt-x", Map.of(), 0);

        // 没有规则时 400 算调用方的问题，原样返回
        assertThat(chat("before").statusCode()).isEqualTo(400);

        admin("POST", "/admin/breaker/rules", "{\"name\":\"上游过载\",\"keyword\":\"OVERLOADED\",\"openSeconds\":300}");
        assertThat(admin("GET", "/admin/breaker/rules", null).body()).contains("\"keyword\":\"OVERLOADED\"");

        HttpResponse<String> r = chat("after");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(log(r).channelId()).isEqualTo(healthyId);
        JsonNode h = channelHealth(busyId);
        assertThat(h.path("state").asString()).isEqualTo("OPEN");
        assertThat(h.path("reason").asString()).contains("上游过载");
    }

    @Test
    void breakerSettingsSavedInAdmin_switchOffAuthRuleUntilRestoredToDefaults() throws Exception {
        JsonNode defaults = json.readTree(admin("GET", "/admin/breaker/settings", null).body());
        assertThat(defaults.path("usingDefaults").asBoolean()).isTrue();
        assertThat(defaults.path("settings").path("windowSize").asInt()).isEqualTo(20);
        assertThat(defaults.path("settings").path("authFailure").path("enabled").asBoolean()).isTrue();

        JsonNode saved = json.readTree(admin("PUT", "/admin/breaker/settings", """
                {"windowSize":50,"minimumCalls":30,"failureRateThreshold":60,"openSeconds":120,"halfOpenCalls":2,
                 "authFailure":{"enabled":false,"openSeconds":600},
                 "quotaExhausted":{"enabled":true,"openSeconds":3600},
                 "retryAfter":{"enabled":true,"openSeconds":600}}""").body());
        assertThat(saved.path("usingDefaults").asBoolean()).isFalse();
        assertThat(saved.path("settings").path("windowSize").asInt()).isEqualTo(50);

        Upstream broken = jsonUpstream(401, "{\"error\":{\"message\":\"invalid api key\"}}");
        Upstream healthy = jsonUpstream(200, "{\"choices\":[]}");
        long brokenId = channel("openai", broken, "bad", "gpt-x", Map.of(), 10);
        channel("openai", healthy, "k", "gpt-x", Map.of(), 0);

        // 鉴权规则关了：401 仍然换渠道，但不会立刻熔断
        assertThat(chat("one").statusCode()).isEqualTo(200);
        assertThat(channelHealth(brokenId).path("state").asString()).isEqualTo("CLOSED");

        // 恢复默认后鉴权规则重新生效
        assertThat(json.readTree(admin("DELETE", "/admin/breaker/settings", null).body())
                .path("usingDefaults").asBoolean()).isTrue();
        assertThat(chat("two").statusCode()).isEqualTo(200);
        assertThat(broken.bodies).hasSize(2);
        assertThat(channelHealth(brokenId).path("state").asString()).isEqualTo("OPEN");
    }

    @Test
    void breakerAdmin_validatesInput() throws Exception {
        assertThat(admin("POST", "/admin/breaker/rules", "{\"name\":\"空\",\"openSeconds\":60}", ADMIN).statusCode())
                .isEqualTo(400);
        assertThat(admin("POST", "/admin/breaker/rules", "{\"name\":\"200\",\"statusCodes\":[200],\"openSeconds\":60}", ADMIN)
                .statusCode()).isEqualTo(400);
        assertThat(admin("PUT", "/admin/breaker/settings", """
                {"windowSize":10,"minimumCalls":20,"failureRateThreshold":50,"openSeconds":60,"halfOpenCalls":1,
                 "authFailure":{"enabled":true,"openSeconds":600},
                 "quotaExhausted":{"enabled":true,"openSeconds":3600},
                 "retryAfter":{"enabled":true,"openSeconds":600}}""", ADMIN).statusCode()).isEqualTo(400);
        assertThat(admin("DELETE", "/admin/breaker/rules/999999", null, ADMIN).statusCode()).isEqualTo(404);
    }

    @Test
    void responsesApi_sameProtocolPassthroughPreservesAdvancedFieldsAndExtractsCachedUsage() throws Exception {
        Upstream u = upstream();
        String sse = """
                event: response.created
                data: {"type":"response.created","response":{"id":"resp_pt_1","status":"in_progress","usage":null}}

                event: response.output_text.delta
                data: {"type":"response.output_text.delta","delta":"hello"}

                event: response.completed
                data: {"type":"response.completed","response":{"id":"resp_pt_1","status":"completed","usage":{"input_tokens":1000,"input_tokens_details":{"cached_tokens":700},"output_tokens":30,"output_tokens_details":{"reasoning_tokens":10},"total_tokens":1030}}}

                """;
        u.response = sse;
        long ch = channel("openai_responses", u, "up-resp-key", "gpt-x", Map.of("gpt-x", "gpt-4.1-resp"), 0);

        HttpResponse<String> r = post("/v1/responses", """
                {
                  "model": "gpt-x",
                  "stream": true,
                  "previous_response_id": "resp_prev_99",
                  "tools": [{"type": "web_search_preview"}],
                  "input": "continue"
                }""", "Authorization", "Bearer " + KEY);

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo(sse);
        assertThat(u.headers.getFirst())
                .containsEntry("path", "/v1/responses")
                .containsEntry("authorization", "Bearer up-resp-key");
        JsonNode sent = json.readTree(u.bodies.getFirst());
        assertThat(sent.path("model").asString()).isEqualTo("gpt-4.1-resp");
        assertThat(sent.path("previous_response_id").asString()).isEqualTo("resp_prev_99");
        assertThat(sent.path("tools").get(0).path("type").asString()).isEqualTo("web_search_preview");

        RequestLog log = log(r);
        assertThat(log.channelId()).isEqualTo(ch);
        assertThat(log.protocol()).isEqualTo("openai_responses");
        assertThat(log.upstreamModel()).isEqualTo("gpt-4.1-resp");
        assertThat(log.inputTokens()).isEqualTo(300);
        assertThat(log.cacheReadTokens()).isEqualTo(700);
        assertThat(log.outputTokens()).isEqualTo(30);
    }

    @Test
    void responsesApi_crossProtocolRoutesToAnthropicGeminiAndOpenAiChat() throws Exception {
        // 1. /v1/responses -> Anthropic 上游
        Upstream an = jsonUpstream(200, """
                {
                  "id": "msg_an_1",
                  "type": "message",
                  "role": "assistant",
                  "model": "claude-x",
                  "content": [{"type": "text", "text": "from anthropic"}],
                  "stop_reason": "end_turn",
                  "stop_sequence": null,
                  "usage": {"input_tokens": 50, "output_tokens": 12, "cache_read_input_tokens": 200}
                }""");
        channel("anthropic", an, "ant-key", "claude-x", Map.of(), 10);

        HttpResponse<String> rAn = post("/v1/responses",
                "{\"model\":\"claude-x\",\"instructions\":\"Be brief\",\"input\":\"hi\"}",
                "Authorization", "Bearer " + KEY);
        assertThat(rAn.statusCode()).isEqualTo(200);
        JsonNode anResp = json.readTree(rAn.body());
        assertThat(anResp.path("object").asString()).isEqualTo("response");
        assertThat(anResp.path("output").get(0).path("content").get(0).path("text").asString()).isEqualTo("from anthropic");
        assertThat(anResp.path("usage").path("input_tokens_details").path("cached_tokens").asLong()).isEqualTo(200);
        assertThat(log(rAn).cacheReadTokens()).isEqualTo(200);

        // 2. /v1/responses -> Gemini 上游
        price("gemini-x", "1", "2", "0.2", "1");
        Upstream gm = jsonUpstream(200, """
                {
                  "responseId": "gem-1",
                  "candidates": [{"content": {"role": "model", "parts": [{"text": "from gemini"}]}, "finishReason": "STOP"}],
                  "usageMetadata": {"promptTokenCount": 100, "candidatesTokenCount": 10, "cachedContentTokenCount": 40}
                }""");
        channel("gemini", gm, "gm-key", "gemini-x", Map.of(), 10);

        HttpResponse<String> rGm = post("/v1/responses",
                "{\"model\":\"gemini-x\",\"input\":\"hi gemini\"}",
                "Authorization", "Bearer " + KEY);
        assertThat(rGm.statusCode()).isEqualTo(200);
        JsonNode gmResp = json.readTree(rGm.body());
        assertThat(gmResp.path("output").get(0).path("content").get(0).path("text").asString()).isEqualTo("from gemini");
        assertThat(log(rGm).inputTokens()).isEqualTo(60);
        assertThat(log(rGm).cacheReadTokens()).isEqualTo(40);

        // 3. /v1/responses -> OpenAI Chat Completions 上游（含流式 SSE 转换）
        Upstream oaChat = upstream();
        oaChat.response = """
                data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1700000000,"model":"gpt-x","choices":[{"index":0,"delta":{"role":"assistant","content":"from chat"}}]}

                data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1700000000,"model":"gpt-x","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1700000000,"model":"gpt-x","choices":[],"usage":{"prompt_tokens":90,"completion_tokens":7,"total_tokens":97,"prompt_tokens_details":{"cached_tokens":30}}}

                data: [DONE]

                """;
        channel("openai", oaChat, "oa-key", "gpt-x", Map.of(), 10);

        HttpResponse<String> rChat = post("/v1/responses",
                "{\"model\":\"gpt-x\",\"stream\":true,\"input\":\"hi chat\"}",
                "Authorization", "Bearer " + KEY);
        assertThat(rChat.statusCode()).isEqualTo(200);
        assertThat(rChat.body())
                .contains("event: response.created")
                .contains("event: response.output_text.delta")
                .contains("from chat")
                .contains("event: response.completed")
                .contains("\"cached_tokens\":30");
        assertThat(log(rChat).inputTokens()).isEqualTo(60);
        assertThat(log(rChat).cacheReadTokens()).isEqualTo(30);
    }

    @Test
    void chatCompletionsAndAnthropicMessages_routeToOpenAiResponsesUpstream() throws Exception {
        Upstream respUp = jsonUpstream(200, """
                {
                  "id": "resp_up_1",
                  "object": "response",
                  "created_at": 1700000000,
                  "status": "completed",
                  "model": "gpt-x",
                  "output": [
                    {
                      "id": "msg_1",
                      "type": "message",
                      "role": "assistant",
                      "status": "completed",
                      "content": [{"type": "output_text", "text": "from responses upstream", "annotations": []}]
                    }
                  ],
                  "usage": {
                    "input_tokens": 120,
                    "input_tokens_details": {"cached_tokens": 50},
                    "output_tokens": 15,
                    "output_tokens_details": {"reasoning_tokens": 0},
                    "total_tokens": 135
                  }
                }""");
        channel("openai_responses", respUp, "resp-key", "gpt-x", Map.of(), 10);

        // 1. /v1/chat/completions -> openai_responses 上游
        HttpResponse<String> rChat = post("/v1/chat/completions",
                "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}",
                "Authorization", "Bearer " + KEY);
        assertThat(rChat.statusCode()).isEqualTo(200);
        JsonNode chatJson = json.readTree(rChat.body());
        assertThat(chatJson.path("choices").get(0).path("message").path("content").asString())
                .isEqualTo("from responses upstream");
        assertThat(respUp.headers.getFirst()).containsEntry("path", "/v1/responses");
        assertThat(log(rChat).inputTokens()).isEqualTo(70);
        assertThat(log(rChat).cacheReadTokens()).isEqualTo(50);

        // 2. /v1/messages -> openai_responses 上游
        HttpResponse<String> rAn = post("/v1/messages",
                "{\"model\":\"gpt-x\",\"max_tokens\":64,\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}",
                "x-api-key", KEY);
        assertThat(rAn.statusCode()).isEqualTo(200);
        JsonNode anJson = json.readTree(rAn.body());
        assertThat(anJson.path("content").get(0).path("text").asString())
                .isEqualTo("from responses upstream");
        assertThat(anJson.path("usage").path("cache_read_input_tokens").asLong()).isEqualTo(50);
    }

    @Test
    void actuatorHealthProbesAndPrometheusMetricsWorkWithoutRedis() throws Exception {
        // 1. liveness / readiness 探针在未配置 Redis 的单机模式下返回 200 UP
        for (String path : List.of("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness")) {
            HttpResponse<String> r = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).as(path).isEqualTo(200);
            assertThat(json.readTree(r.body()).path("status").asString()).isEqualTo("UP");
        }

        // 2. 发一次转发请求后，Prometheus 端点能采到网关自定义指标
        Upstream up = jsonUpstream(200, """
                {"id":"m1","object":"chat.completion","model":"gpt-x",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""");
        channel("openai", up, "k", "gpt-x", Map.of(), 10);
        HttpResponse<String> relayRes = post("/v1/chat/completions",
                "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}]}",
                "Authorization", "Bearer " + KEY);
        assertThat(relayRes.statusCode()).isEqualTo(200);

        HttpResponse<String> prom = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/prometheus")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(prom.statusCode()).isEqualTo(200);
        assertThat(prom.body())
                .contains("gateway_relay_requests_total")
                .contains("gateway_relay_duration_seconds")
                .contains("gateway_relay_tokens_total");
    }

    @Test
    void crossModelFallbackBillsAtExecutedModelAndRecordsAttempts() throws Exception {
        // 主模型（昂贵）返回 503，降级模型（便宜）返回 200
        HttpResponse<String> mBackup = admin("PUT", "/admin/models", """
                {"name":"gpt-backup","inputPrice":1,"outputPrice":2,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":[]}""");
        assertThat(mBackup.statusCode()).isEqualTo(200);
        HttpResponse<String> mPrimary = admin("PUT", "/admin/models", """
                {"name":"gpt-primary","inputPrice":100,"outputPrice":200,"cacheReadPrice":0,"cacheWritePrice":0,
                 "aliases":[],"fallbackModels":["gpt-backup"]}""");
        assertThat(mPrimary.statusCode()).isEqualTo(200);

        Upstream broken = jsonUpstream(503, "{\"error\":{\"message\":\"primary overloaded\"}}");
        Upstream healthy = jsonUpstream(200, """
                {"id":"m2","object":"chat.completion","model":"gpt-backup",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"from backup"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":1000,"completion_tokens":500,"total_tokens":1500}}""");
        channel("openai", broken, "k1", "gpt-primary", Map.of(), 10);
        channel("openai", healthy, "k2", "gpt-backup", Map.of(), 10);

        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                        .header("Authorization", "Bearer " + KEY)
                        .header("Content-Type", "application/json")
                        .header("User-Agent", "claude-code/2.1.0")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"model\":\"gpt-primary\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("x-fallback-model")).contains("gpt-backup");
        assertThat(json.readTree(res.body()).at("/choices/0/message/content").asString()).isEqualTo("from backup");

        RequestLog trace = log(res);
        assertThat(trace.model()).isEqualTo("gpt-backup");
        assertThat(trace.fallbackFromModel()).isEqualTo("gpt-primary");
        assertThat(trace.fallbackReason()).isEqualTo("model_fallback");
        assertThat(trace.clientApp()).isEqualTo("Claude Code");
        assertThat(trace.attempts()).hasSize(2);
        assertThat(trace.attempts().get(0).model()).isEqualTo("gpt-primary");
        assertThat(trace.attempts().get(1).model()).isEqualTo("gpt-backup");
        // 按 gpt-backup 计费：(1000 * 1 + 500 * 2) / 1_000_000 = $0.002000，而不是 gpt-primary 的 $0.20
        assertThat(trace.cost()).isEqualByComparingTo("0.002");

        // 按 clientApp 筛选 Trace 与统计维度分组均生效
        HttpResponse<String> filteredLogs = admin("GET", "/admin/logs?clientApp=Claude+Code", null);
        assertThat(filteredLogs.statusCode()).isEqualTo(200);
        assertThat(json.readTree(filteredLogs.body()).path("total").asLong()).isGreaterThanOrEqualTo(1);

        HttpResponse<String> clientBreakdown = admin("GET", "/admin/stats/breakdown?hours=24&groupBy=client", null);
        assertThat(clientBreakdown.statusCode()).isEqualTo(200);
        assertThat(clientBreakdown.body()).contains("Claude Code");
    }

    @Test
    void apiKeyGovernanceEnforcesAllowlistExpirationBudgetFallbackTpmAndExemptsFreeModels() throws Exception {
        // 准备昂贵模型、预算降级模型、免费模型
        assertThat(admin("PUT", "/admin/models", """
                {"name":"m-free","inputPrice":0,"outputPrice":0,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":[]}""").statusCode()).isEqualTo(200);
        assertThat(admin("PUT", "/admin/models", """
                {"name":"m-cheap","inputPrice":1,"outputPrice":1,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":[]}""").statusCode()).isEqualTo(200);
        assertThat(admin("PUT", "/admin/models", """
                {"name":"m-pro","inputPrice":1000,"outputPrice":1000,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":[]}""").statusCode()).isEqualTo(200);

        Upstream up = jsonUpstream(200, """
                {"id":"m3","object":"chat.completion","model":"any",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":1000,"completion_tokens":1000,"total_tokens":2000}}""");
        channel("openai", up, "k", "m-pro", Map.of(), 10);
        channel("openai", up, "k", "m-cheap", Map.of(), 10);
        channel("openai", up, "k", "m-free", Map.of(), 10);

        // 1. 创建一个带模型白名单、$1 日预算 + 预算降级到 m-cheap + 3000 TPM 的 Key
        HttpResponse<String> created = admin("POST", "/admin/users/" + userId + "/keys", """
                {"name":"agent-key","tpmLimit":3000,"budgetUsd":1.0,"budgetPeriod":"daily",
                 "budgetFallbackModel":"m-cheap","allowedModels":["m-pro","m-free"]}""");
        assertThat(created.statusCode()).isEqualTo(200);
        String agentKey = json.readTree(created.body()).path("key").asString();

        // /v1/models 只返回白名单内模型
        HttpResponse<String> modelsRes = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/models"))
                        .header("Authorization", "Bearer " + agentKey).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(modelsRes.statusCode()).isEqualTo(200);
        assertThat(modelsRes.body()).contains("m-pro").contains("m-free").doesNotContain("m-cheap");

        // 访问白名单外模型返回 403
        HttpResponse<String> forbidden = post("/v1/chat/completions",
                "{\"model\":\"m-cheap\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "Authorization", "Bearer " + agentKey);
        assertThat(forbidden.statusCode()).isEqualTo(403);

        // 第 1 次调 m-pro 成功，产生 $2.00 费用（超出 $1.00 日预算）且记录 2000 tokens
        HttpResponse<String> first = post("/v1/chat/completions",
                "{\"model\":\"m-pro\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "Authorization", "Bearer " + agentKey);
        assertThat(first.statusCode()).isEqualTo(200);

        // 第 2 次调 m-pro：预算已超限，自动触发 budget_fallback 降级到 m-cheap（且仍放行，同时记录 2000 tokens 累计到 4000 > 3000 TPM）
        HttpResponse<String> second = post("/v1/chat/completions",
                "{\"model\":\"m-pro\",\"messages\":[{\"role\":\"user\",\"content\":\"hi2\"}]}",
                "Authorization", "Bearer " + agentKey);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.headers().firstValue("x-fallback-model")).contains("m-cheap");
        RequestLog secondLog = log(second);
        assertThat(secondLog.model()).isEqualTo("m-cheap");
        assertThat(secondLog.fallbackFromModel()).isEqualTo("m-pro");
        assertThat(secondLog.fallbackReason()).isEqualTo("budget_fallback");

        // 第 3 次请求：已超过 3000 TPM，返回 429
        HttpResponse<String> tpmBlocked = post("/v1/chat/completions",
                "{\"model\":\"m-pro\",\"messages\":[{\"role\":\"user\",\"content\":\"hi3\"}]}",
                "Authorization", "Bearer " + agentKey);
        assertThat(tpmBlocked.statusCode()).isEqualTo(429);

        // 2. 余额归零时，/v1/models 与免费模型 m-free 依然畅通（避免 LiteLLM 预算耗尽误杀）
        UserEntity u = users.findById(userId).orElseThrow();
        users.addBalance(userId, u.toAccount().balance().negate());
        HttpResponse<String> freeOk = post("/v1/chat/completions",
                "{\"model\":\"m-free\",\"messages\":[{\"role\":\"user\",\"content\":\"free\"}]}",
                "Authorization", "Bearer " + KEY);
        assertThat(freeOk.statusCode()).isEqualTo(200);
        HttpResponse<String> modelsStillOk = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/models"))
                        .header("Authorization", "Bearer " + KEY).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(modelsStillOk.statusCode()).isEqualTo(200);

        // 3. 过期 Key 返回 401
        HttpResponse<String> expiredCreated = admin("POST", "/admin/users/" + userId + "/keys", """
                {"name":"expired-key","expiresAt":"2020-01-01T00:00:00Z"}""");
        assertThat(expiredCreated.statusCode()).isEqualTo(200);
        String expiredKey = json.readTree(expiredCreated.body()).path("key").asString();
        HttpResponse<String> expiredRes = post("/v1/chat/completions",
                "{\"model\":\"m-free\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "Authorization", "Bearer " + expiredKey);
        assertThat(expiredRes.statusCode()).isEqualTo(401);
    }

    @Test
    void traceRetentionSettingsAndManualCleanupWork() throws Exception {
        HttpResponse<String> getRes = admin("GET", "/admin/logs/retention", null);
        assertThat(getRes.statusCode()).isEqualTo(200);
        JsonNode initial = json.readTree(getRes.body());
        assertThat(initial.path("previewRetentionDays").asInt()).isEqualTo(7);
        assertThat(initial.path("logRetentionDays").asInt()).isEqualTo(90);

        // 校验非法策略：快照保留天数大于日志保留天数
        HttpResponse<String> invalid = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/admin/logs/retention"))
                        .header("Authorization", "Bearer " + ADMIN)
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(
                                "{\"previewRetentionDays\":30,\"logRetentionDays\":7,\"autoCleanupEnabled\":true}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(invalid.statusCode()).isEqualTo(400);

        HttpResponse<String> updated = admin("PUT", "/admin/logs/retention", """
                {"previewRetentionDays":14,"logRetentionDays":60,"autoCleanupEnabled":false}""");
        assertThat(updated.statusCode()).isEqualTo(200);
        assertThat(json.readTree(updated.body()).path("previewRetentionDays").asInt()).isEqualTo(14);
        assertThat(json.readTree(updated.body()).path("autoCleanupEnabled").asBoolean()).isFalse();

        HttpResponse<String> runRes = admin("POST", "/admin/logs/retention/run", "{}");
        assertThat(runRes.statusCode()).isEqualTo(200);
        assertThat(json.readTree(runRes.body()).path("lastCleanupAt").asString()).isNotBlank();
    }

    @Test
    void alertWebhooksCrudAndSignedTestDeliveryWork() throws Exception {
        Upstream receiver = jsonUpstream(200, "{\"ok\":true}");
        String createBody = """
                {
                  "name": "ops-hook",
                  "provider": "generic",
                  "url": "%s/alerts",
                  "secret": "webhook-signing-secret",
                  "events": ["channel_tripped", "channel_degraded", "user_low_balance"],
                  "lowBalanceThreshold": 10.0,
                  "cooldownSeconds": 60,
                  "enabled": true
                }""".formatted(receiver.url());
        HttpResponse<String> created = admin("POST", "/admin/alerts/webhooks", createBody);
        assertThat(created.statusCode()).isEqualTo(200);
        JsonNode hook = json.readTree(created.body());
        long id = hook.path("id").asLong();
        assertThat(hook.path("hasSecret").asBoolean()).isTrue();
        assertThat(created.body()).doesNotContain("webhook-signing-secret");

        HttpResponse<String> testRes = admin("POST", "/admin/alerts/webhooks/" + id + "/test", "{}");
        assertThat(testRes.statusCode()).isEqualTo(200);
        assertThat(json.readTree(testRes.body()).path("ok").asBoolean()).isTrue();
        assertThat(receiver.bodies).hasSize(1);
        assertThat(receiver.bodies.getFirst()).contains("测试告警通知连通性");
        assertThat(receiver.headers.getFirst()).containsEntry("path", "/alerts");

        HttpResponse<String> listRes = admin("GET", "/admin/alerts/webhooks", null);
        assertThat(listRes.statusCode()).isEqualTo(200);
        assertThat(json.readTree(listRes.body()).get(0).path("lastStatus").asInt()).isEqualTo(200);

        HttpResponse<String> deleted = admin("DELETE", "/admin/alerts/webhooks/" + id, null);
        assertThat(deleted.statusCode()).isEqualTo(200);
    }

    @Test
    void slowRoutingSettingsPersistAndExposeDegradedChannelHealth() throws Exception {
        HttpResponse<String> getRes = admin("GET", "/admin/breaker/settings", null);
        assertThat(getRes.statusCode()).isEqualTo(200);
        JsonNode initial = json.readTree(getRes.body()).path("settings").path("slowRouting");
        assertThat(initial.path("enabled").asBoolean()).isTrue();
        assertThat(initial.path("ttftThresholdMs").asInt()).isEqualTo(5000);

        HttpResponse<String> saved = admin("PUT", "/admin/breaker/settings", """
                {
                  "windowSize": 20, "minimumCalls": 10, "failureRateThreshold": 50,
                  "openSeconds": 60, "halfOpenCalls": 1,
                  "authFailure": {"enabled": true, "openSeconds": 600},
                  "quotaExhausted": {"enabled": true, "openSeconds": 3600},
                  "retryAfter": {"enabled": true, "openSeconds": 600},
                  "slowRouting": {"enabled": true, "ttftThresholdMs": 600, "windowSize": 5, "minimumCalls": 2, "degradeSeconds": 60}
                }""");
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(json.readTree(saved.body()).at("/settings/slowRouting/ttftThresholdMs").asInt()).isEqualTo(600);
    }

    @Test
    void embeddingsSupportOpenAiPassthroughGlmGeminiFallbackBillingAndChannelProbe() throws Exception {
        // 1. OpenAI 同协议直通 + 计费 + Trace (protocol=openai_embeddings) + 后台向量探活
        price("text-embedding-3-small", "0.02", "0", "0", "0");
        Upstream openaiUp = jsonUpstream(200, """
                {"object":"list","data":[{"object":"embedding","index":0,"embedding":[0.11,0.22]}],"model":"text-embedding-3-small","usage":{"prompt_tokens":100000,"total_tokens":100000}}""");
        long openaiChannelId = channel("openai", openaiUp, "sk-emb-up", "text-embedding-3-small", Map.of(), 10);

        HttpResponse<String> openaiRes = post("/v1/embeddings", """
                {"model":"text-embedding-3-small","input":["hello","world"],"dimensions":512}""",
                "Authorization", "Bearer " + KEY);
        assertThat(openaiRes.statusCode()).isEqualTo(200);
        assertThat(openaiUp.headers.getFirst()).containsEntry("path", "/v1/embeddings");
        assertThat(json.readTree(openaiUp.bodies.getFirst()).path("dimensions").asInt()).isEqualTo(512);
        RequestLog embLog = log(openaiRes);
        assertThat(embLog.protocol()).isEqualTo("openai_embeddings");
        assertThat(embLog.inputTokens()).isEqualTo(100_000);
        assertThat(embLog.outputTokens()).isZero();
        assertThat(embLog.cost()).isEqualByComparingTo("0.002000"); // 100k * $0.02 / 1M
        assertThat(embLog.messageCount()).isEqualTo(2);

        // 后台「测试渠道」检测到向量模型时自动发 POST /v1/embeddings
        HttpResponse<String> probeRes = admin("POST", "/admin/channels/" + openaiChannelId + "/test",
                "{\"model\":\"text-embedding-3-small\"}");
        assertThat(probeRes.statusCode()).isEqualTo(200);
        assertThat(json.readTree(probeRes.body()).path("ok").asBoolean()).isTrue();
        assertThat(openaiUp.headers.getLast()).containsEntry("path", "/v1/embeddings");

        // 2. GLM 原生路径 /embeddings（不拼 /v1）
        price("embedding-3", "0.07", "0", "0", "0");
        Upstream glmUp = jsonUpstream(200, """
                {"object":"list","data":[{"object":"embedding","index":0,"embedding":[0.33,0.44]}],"model":"embedding-3","usage":{"prompt_tokens":50,"total_tokens":50}}""");
        channel("glm", glmUp, "sk-glm-up", "embedding-3", Map.of(), 10);
        HttpResponse<String> glmRes = post("/v1/embeddings", """
                {"model":"embedding-3","input":"智谱向量测试"}""", "Authorization", "Bearer " + KEY);
        assertThat(glmRes.statusCode()).isEqualTo(200);
        assertThat(glmUp.headers.getFirst()).containsEntry("path", "/embeddings");

        // 3. Gemini 跨协议转换（OpenAI /v1/embeddings -> Gemini :batchEmbedContents，含 base64 编码）
        price("gemini-embedding-001", "0.15", "0", "0", "0");
        Upstream geminiUp = jsonUpstream(200, """
                {"embeddings":[{"values":[0.5,-1.25],"statistics":{"tokenCount":12}},{"values":[1.0,2.0],"statistics":{"tokenCount":8}}]}""");
        channel("gemini", geminiUp, "AIza-emb", "gemini-embedding-001", Map.of(), 10);
        HttpResponse<String> geminiRes = post("/v1/embeddings", """
                {"model":"gemini-embedding-001","input":["doc1","doc2"],"dimensions":256,"encoding_format":"base64"}""",
                "Authorization", "Bearer " + KEY);
        assertThat(geminiRes.statusCode()).isEqualTo(200);
        assertThat(geminiUp.headers.getFirst()).containsEntry("path", "/v1beta/models/gemini-embedding-001:batchEmbedContents");
        JsonNode geminiOut = json.readTree(geminiRes.body());
        assertThat(geminiOut.path("object").asString()).isEqualTo("list");
        assertThat(geminiOut.path("data")).hasSize(2);
        assertThat(geminiOut.at("/data/0/embedding").isString()).isTrue();
        assertThat(geminiOut.at("/usage/prompt_tokens").asLong()).isEqualTo(20);

        // 4. 不支持向量的渠道（Anthropic）优雅跳过并跨模型降级到 OpenAI 向量模型
        price("emb-primary", "0.05", "0", "0", "0");
        ModelEntity primaryModel = models.findById("emb-primary").orElseThrow();
        primaryModel.replaceFallbackModels(List.of("text-embedding-3-small"));
        models.save(primaryModel);
        Upstream anthUp = jsonUpstream(200, "{}");
        channel("anthropic", anthUp, "sk-ant", "emb-primary", Map.of(), 10);
        caches.getCacheNames().forEach(n -> { var c = caches.getCache(n); if (c != null) c.clear(); });

        HttpResponse<String> fbRes = post("/v1/embeddings", """
                {"model":"emb-primary","input":"fallback test"}""", "Authorization", "Bearer " + KEY);
        assertThat(fbRes.statusCode()).isEqualTo(200);
        assertThat(fbRes.headers().firstValue("x-fallback-model")).contains("text-embedding-3-small");
        assertThat(anthUp.bodies).isEmpty();

        // 5. 缺少 input 返回 400
        HttpResponse<String> badRes = post("/v1/embeddings", """
                {"model":"text-embedding-3-small"}""", "Authorization", "Bearer " + KEY);
        assertThat(badRes.statusCode()).isEqualTo(400);
    }

    @Test
    void opsAuditLogsConfigExportImportAndResilienceMatrixWork() throws Exception {
        // 1. 执行一组管理写操作，验证审计日志自动记录且绝不泄露上游明文密钥
        HttpResponse<String> putModel = admin("PUT", "/admin/models", """
                {"name":"ops-model-a","inputPrice":1.0,"outputPrice":2.0,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":["ops-a"]}""");
        assertThat(putModel.statusCode()).isEqualTo(200);

        Upstream up = jsonUpstream(200, "{}");
        HttpResponse<String> createCh = admin("POST", "/admin/channels", """
                {
                  "name": "ops-ch-1",
                  "protocol": "openai",
                  "baseUrl": "%s",
                  "apiKey": "sk-top-secret-never-audit",
                  "deployments": [{"model":"ops-model-a","upstreamModel":"ops-model-a"}],
                  "priority": 10, "weight": 1, "enabled": true
                }""".formatted(up.url()));
        assertThat(createCh.statusCode()).isEqualTo(200);

        HttpResponse<String> topUp = admin("POST", "/admin/users/" + userId + "/topup", "{\"amount\":25}");
        assertThat(topUp.statusCode()).isEqualTo(200);

        HttpResponse<String> auditRes = admin("GET", "/admin/ops/audit-logs?page=1&size=20", null);
        assertThat(auditRes.statusCode()).isEqualTo(200);
        assertThat(auditRes.body()).doesNotContain("sk-top-secret-never-audit");
        JsonNode auditItems = json.readTree(auditRes.body()).path("items");
        assertThat(auditItems.size()).isGreaterThanOrEqualTo(3);

        // 2. 导出脱敏快照：不含明文 apiKey
        HttpResponse<String> exportRes = admin("GET", "/admin/ops/config/export", null);
        assertThat(exportRes.statusCode()).isEqualTo(200);
        assertThat(exportRes.body()).doesNotContain("sk-top-secret-never-audit");
        assertThat(json.readTree(exportRes.body()).path("schemaVersion").asInt()).isEqualTo(1);

        // 3. Dry-Run 预检导入：含新模型、降级链、自定义熔断规则与不存在渠道提示
        String importPayload = """
                {
                  "mode": "merge",
                  "dryRun": true,
                  "snapshot": {
                    "schemaVersion": 1,
                    "models": [
                      {"name":"ops-model-b","inputPrice":0.5,"outputPrice":1.0,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":[],"fallbackModels":[]},
                      {"name":"ops-model-a","inputPrice":1.2,"outputPrice":2.4,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":["ops-a"],"fallbackModels":["ops-model-b"]}
                    ],
                    "breakerRules": [
                      {"name":"ops-rule-529","statusCodes":[529],"keyword":"overloaded","openSeconds":120,"enabled":true}
                    ],
                    "channels": [
                      {"name":"ops-missing-ch","protocol":"openai","baseUrl":"https://api.example.com","deployments":{"ops-model-b":"ops-model-b"},"priority":5,"weight":1,"enabled":true}
                    ],
                    "alertWebhooks": []
                  }
                }""";
        HttpResponse<String> dryRes = admin("POST", "/admin/ops/config/import", importPayload);
        assertThat(dryRes.statusCode()).isEqualTo(200);
        JsonNode dryNode = json.readTree(dryRes.body());
        assertThat(dryNode.path("dryRun").asBoolean()).isTrue();
        assertThat(dryNode.path("modelsCreated").asInt()).isEqualTo(1);
        assertThat(dryNode.path("modelsUpdated").asInt()).isEqualTo(1);
        assertThat(dryNode.path("channelsSkipped").asInt()).isEqualTo(1);
        assertThat(dryNode.path("warnings")).hasSize(1);
        // Dry-Run 不改库
        assertThat(models.existsById("ops-model-b")).isFalse();

        // 4. 正式导入
        HttpResponse<String> applyRes = admin("POST", "/admin/ops/config/import",
                importPayload.replace("\"dryRun\": true", "\"dryRun\": false"));
        assertThat(applyRes.statusCode()).isEqualTo(200);
        assertThat(models.existsById("ops-model-b")).isTrue();
        assertThat(models.findById("ops-model-a").orElseThrow().getFallbackModels()).containsExactly("ops-model-b");

        // 5. 循环降级链导入被拒绝（400）
        String cyclicPayload = """
                {
                  "mode": "merge",
                  "dryRun": true,
                  "snapshot": {
                    "schemaVersion": 1,
                    "models": [
                      {"name":"cyc-a","inputPrice":1,"outputPrice":1,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":[],"fallbackModels":["cyc-b"]},
                      {"name":"cyc-b","inputPrice":1,"outputPrice":1,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":[],"fallbackModels":["cyc-a"]}
                    ]
                  }
                }""";
        HttpResponse<String> cycRes = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/admin/ops/config/import"))
                        .header("Authorization", "Bearer " + ADMIN)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(cyclicPayload)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(cycRes.statusCode()).isEqualTo(400);

        // 6. 模型 × 渠道容灾矩阵：ops-model-a 有 1 健康渠道 + 降级链 -> healthy；ops-model-b 无渠道 -> unavailable
        HttpResponse<String> matrixRes = admin("GET", "/admin/ops/matrix", null);
        assertThat(matrixRes.statusCode()).isEqualTo(200);
        JsonNode matrix = json.readTree(matrixRes.body());
        assertThat(matrix.at("/summary/totalChannels").asInt()).isGreaterThanOrEqualTo(1);
        Map<String, String> riskByModel = new java.util.HashMap<>();
        for (JsonNode row : matrix.path("rows")) {
            riskByModel.put(row.path("model").asString(), row.path("riskLevel").asString());
        }
        assertThat(riskByModel).containsEntry("ops-model-a", "healthy");
        assertThat(riskByModel).containsEntry("ops-model-b", "unavailable");
    }

    @Test
    void channelPriceMultiplierAppliesPerServedChannelAndSupportsFailover() throws Exception {
        // gpt-x 基准价：input=$2/M, output=$8/M；1M input + 0 output 基准费用 = $2.0
        Upstream primary = jsonUpstream(200,
                "{\"choices\":[],\"usage\":{\"prompt_tokens\":1000000,\"completion_tokens\":0}}");
        Upstream backup = jsonUpstream(200,
                "{\"choices\":[],\"usage\":{\"prompt_tokens\":1000000,\"completion_tokens\":0}}");

        long primaryId = json.readTree(admin("POST", "/admin/channels", """
                {"name":"ch-premium","protocol":"openai","baseUrl":"%s","apiKey":"k1",
                 "deployments":[{"model":"gpt-x"}],
                 "priority":20,"weight":1,"priceMultiplier":1.5,"enabled":true}""".formatted(primary.url())).body())
                .path("id").asLong();
        admin("POST", "/admin/channels", """
                {"name":"ch-discount","protocol":"openai","baseUrl":"%s","apiKey":"k2",
                 "deployments":[{"model":"gpt-x"}],
                 "priority":10,"weight":1,"priceMultiplier":0.5,"enabled":true}""".formatted(backup.url()));

        // 1. 命中主渠道（1.5x）：$2 * 1.5 = $3.0
        RequestLog first = log(chatWith(KEY, "gpt-x"));
        assertThat(first.channelId()).isEqualTo(primaryId);
        assertThat(first.cost()).isEqualByComparingTo("3.0");

        // 2. 主渠道故障切换至备渠道（0.5x）：$2 * 0.5 = $1.0
        primary.status = 503;
        primary.response = "{\"error\":\"down\"}";
        RequestLog second = log(chatWith(KEY, "gpt-x"));
        assertThat(second.channelId()).isNotEqualTo(primaryId);
        assertThat(second.cost()).isEqualByComparingTo("1.0");

        // 3. 将备渠道改为 0x 免费渠道：费用为 $0
        admin("PUT", "/admin/channels/" + second.channelId(), """
                {"name":"ch-discount","protocol":"openai","baseUrl":"%s",
                 "deployments":[{"model":"gpt-x"}],
                 "priority":10,"weight":1,"priceMultiplier":0,"enabled":true}""".formatted(backup.url()));
        RequestLog third = log(chatWith(KEY, "gpt-x"));
        assertThat(third.cost()).isEqualByComparingTo("0");

        // 4. 配置快照导出应携带渠道 priceMultiplier
        JsonNode snap = json.readTree(admin("GET", "/admin/ops/config/export", null).body());
        JsonNode exportedPrimary = snap.path("channels").valueStream()
                .filter(c -> "ch-premium".equals(c.path("name").asString()))
                .findFirst().orElseThrow();
        assertThat(exportedPrimary.path("priceMultiplier").decimalValue()).isEqualByComparingTo("1.5");
    }

    @Test
    void customFallbackPolicySupportsMixedCrossModelNodesRefusalEmptyAndStreaming() throws Exception {
        // 准备两个模型：gpt-x (已存在: $2/$8) 和 backup-model ($1/$2)
        admin("PUT", "/admin/models", """
                {"name":"backup-model","inputPrice":1,"outputPrice":2,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":[]}""");

        // 单渠道同时部署 gpt-x 与 backup-model（覆盖“单渠道跨模型兜底 + 拒答/空响应降级”核心场景）
        Upstream singleUp = new Upstream();
        singleUp.server.removeContext("/");
        singleUp.server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            singleUp.bodies.add(body);
            JsonNode reqNode = json.readTree(body);
            String reqModel = reqNode.path("model").asString("");
            boolean stream = reqNode.path("stream").asBoolean(false);
            String prompt = reqNode.at("/messages/0/content").asString("");

            byte[] out;
            String ct;
            int status = 200;
            if ("gpt-x".equals(reqModel)) {
                if ("trigger-refusal".equals(prompt)) {
                    ct = "application/json";
                    out = """
                            {"id":"r1","choices":[{"message":{"role":"assistant","content":"Sorry, I cannot assist with that."},"finish_reason":"content_filter"}],
                             "usage":{"prompt_tokens":100,"completion_tokens":10}}""".getBytes(StandardCharsets.UTF_8);
                } else if ("trigger-empty".equals(prompt)) {
                    ct = "application/json";
                    out = """
                            {"id":"r2","choices":[{"message":{"role":"assistant","content":"   "},"finish_reason":"stop"}],
                             "usage":{"prompt_tokens":100,"completion_tokens":0}}""".getBytes(StandardCharsets.UTF_8);
                } else if ("trigger-stream-empty".equals(prompt) && stream) {
                    ct = "text/event-stream";
                    out = "data: {\"id\":\"s1\",\"choices\":[{\"delta\":{\"role\":\"assistant\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                            .getBytes(StandardCharsets.UTF_8);
                } else if ("trigger-stream-refusal".equals(prompt) && stream) {
                    ct = "text/event-stream";
                    out = ("data: {\"id\":\"s2\",\"choices\":[{\"delta\":{\"content\":\"Sorry, I cannot help.\"}}]}\n\n"
                            + "data: {\"id\":\"s2\",\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
                            .getBytes(StandardCharsets.UTF_8);
                } else if ("trigger-500".equals(prompt)) {
                    status = 500;
                    ct = "application/json";
                    out = "{\"error\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
                } else if ("trigger-429".equals(prompt)) {
                    status = 429;
                    ct = "application/json";
                    out = "{\"error\":\"rate_limited\"}".getBytes(StandardCharsets.UTF_8);
                } else {
                    ct = "application/json";
                    out = """
                            {"id":"ok1","choices":[{"message":{"role":"assistant","content":"primary-ok"},"finish_reason":"stop"}],
                             "usage":{"prompt_tokens":100,"completion_tokens":10}}""".getBytes(StandardCharsets.UTF_8);
                }
            } else {
                // backup-model 兜底回答
                if (stream) {
                    ct = "text/event-stream";
                    out = ("data: {\"id\":\"b1\",\"choices\":[{\"delta\":{\"content\":\"backup-stream-ok\"}}]}\n\n"
                            + "data: {\"id\":\"b1\",\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1000000,\"completion_tokens\":0}}\n\n"
                            + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                } else {
                    ct = "application/json";
                    out = """
                            {"id":"b2","choices":[{"message":{"role":"assistant","content":"backup-ok"},"finish_reason":"stop"}],
                             "usage":{"prompt_tokens":1000000,"completion_tokens":0}}""".getBytes(StandardCharsets.UTF_8);
                }
            }
            ex.getResponseHeaders().set("Content-Type", ct);
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        });
        upstreams.add(singleUp);

        long chId = json.readTree(admin("POST", "/admin/channels", """
                {"name":"ch-single","protocol":"openai","baseUrl":"%s","apiKey":"k1",
                 "deployments":[{"model":"gpt-x"},{"model":"backup-model"}],
                 "priority":10,"weight":1,"enabled":true}""".formatted(singleUp.url())).body())
                .path("id").asLong();

        // 1. 配置自定义混合路径：第 1 步指定 ch-single/gpt-x -> 第 2 步自动选渠道 backup-model；开启空响应与拒答降级
        HttpResponse<String> putPolicyRes = admin("PUT", "/admin/models/fallback-policy", """
                {
                  "model": "gpt-x",
                  "fallbackPolicy": {
                    "enabled": true,
                    "defaultTriggers": {
                      "errorMode": "default",
                      "errorTypes": [],
                      "onEmptyResponse": true,
                      "onRefusal": true,
                      "refusalKeywords": ["I cannot help"]
                    },
                    "steps": [
                      {"model": "gpt-x", "channelId": %d, "ignoreBreaker": false},
                      {"model": "backup-model", "channelId": null, "ignoreBreaker": false}
                    ]
                  }
                }""".formatted(chId));
        assertThat(putPolicyRes.statusCode()).isEqualTo(200);

        // 2. 非流式拒答触发降级：同渠道切到 backup-model，按 backup-model 计费（$1.0），响应头返回 x-fallback-model
        HttpResponse<String> refusalRes = chatBody(KEY,
                "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"trigger-refusal\"}]}");
        assertThat(refusalRes.statusCode()).isEqualTo(200);
        assertThat(refusalRes.body()).contains("backup-ok");
        assertThat(refusalRes.headers().firstValue("x-fallback-model")).contains("backup-model");
        RequestLog refusalLog = log(refusalRes);
        assertThat(refusalLog.model()).isEqualTo("backup-model");
        assertThat(refusalLog.fallbackFromModel()).isEqualTo("gpt-x");
        assertThat(refusalLog.fallbackReason()).isEqualTo("refusal_fallback");
        assertThat(refusalLog.cost()).isEqualByComparingTo("1.0");
        assertThat(refusalLog.attempts()).hasSize(2);
        assertThat(refusalLog.attempts().getFirst().error()).contains("拒答触发降级");

        // 3. 非流式空响应触发降级
        HttpResponse<String> emptyRes = chatBody(KEY,
                "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"trigger-empty\"}]}");
        assertThat(emptyRes.statusCode()).isEqualTo(200);
        assertThat(emptyRes.body()).contains("backup-ok");
        RequestLog emptyLog = log(emptyRes);
        assertThat(emptyLog.fallbackReason()).isEqualTo("empty_response_fallback");
        assertThat(emptyLog.attempts().getFirst().error()).contains("空响应触发降级");

        // 4. 流式空响应与流式关键词拒答均在首段门控拦截并无缝切换至 backup-model
        HttpResponse<String> streamEmptyRes = chatBody(KEY,
                "{\"model\":\"gpt-x\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"trigger-stream-empty\"}]}");
        assertThat(streamEmptyRes.statusCode()).isEqualTo(200);
        assertThat(streamEmptyRes.body()).contains("backup-stream-ok");
        assertThat(streamEmptyRes.headers().firstValue("x-fallback-model")).contains("backup-model");
        assertThat(log(streamEmptyRes).fallbackReason()).isEqualTo("empty_response_fallback");

        HttpResponse<String> streamRefusalRes = chatBody(KEY,
                "{\"model\":\"gpt-x\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"trigger-stream-refusal\"}]}");
        assertThat(streamRefusalRes.statusCode()).isEqualTo(200);
        assertThat(streamRefusalRes.body()).contains("backup-stream-ok");
        assertThat(log(streamRefusalRes).fallbackReason()).isEqualTo("refusal_fallback");

        // 5. 自定义错误过滤模式：仅 429 降级，500 直接返回客户端
        assertThat(admin("PUT", "/admin/models/fallback-policy", """
                {
                  "model": "gpt-x",
                  "fallbackPolicy": {
                    "enabled": true,
                    "defaultTriggers": {
                      "errorMode": "custom",
                      "errorTypes": ["rate_limit"],
                      "onEmptyResponse": false,
                      "onRefusal": false,
                      "refusalKeywords": []
                    },
                    "steps": [
                      {"model": "gpt-x", "channelId": %d, "ignoreBreaker": true},
                      {"model": "backup-model", "channelId": null, "ignoreBreaker": true}
                    ]
                  }
                }""".formatted(chId)).statusCode()).isEqualTo(200);

        HttpResponse<String> err500 = chatBody(KEY,
                "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"trigger-500\"}]}");
        assertThat(err500.statusCode()).isEqualTo(500);

        HttpResponse<String> err429 = chatBody(KEY,
                "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"trigger-429\"}]}");
        assertThat(err429.statusCode()).isEqualTo(200);
        assertThat(err429.body()).contains("backup-ok");
        assertThat(log(err429).fallbackReason()).isEqualTo("custom_fallback");

        // 6. 删除被自定义降级路径引用的渠道应返回 409 冲突保护
        HttpResponse<String> delCh = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/admin/channels/" + chId))
                        .header("Authorization", "Bearer " + ADMIN)
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(delCh.statusCode()).isEqualTo(409);

        // 7. 配置快照导出包含按 channelName 映射的 fallbackPolicy，且重新导入可完整还原
        JsonNode exported = json.readTree(admin("GET", "/admin/ops/config/export", null).body());
        JsonNode exportedGptX = exported.path("models").valueStream()
                .filter(m -> "gpt-x".equals(m.path("name").asString()))
                .findFirst().orElseThrow();
        assertThat(exportedGptX.at("/fallbackPolicy/enabled").asBoolean()).isTrue();
        assertThat(exportedGptX.at("/fallbackPolicy/steps/0/channelName").asString()).isEqualTo("ch-single");
        assertThat(exportedGptX.at("/fallbackPolicy/steps/1/model").asString()).isEqualTo("backup-model");
    }

    private HttpResponse<String> chatBody(String apiKey, String jsonBody) throws Exception {
        return chatBodyWithHeaders(apiKey, jsonBody, Map.of());
    }

    private HttpResponse<String> chatBodyWithHeaders(String apiKey, String jsonBody, Map<String, String> extraHeaders)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/chat/completions"))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json");
        extraHeaders.forEach(b::header);
        return client.send(b.POST(HttpRequest.BodyPublishers.ofString(jsonBody)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void customSessionHeadersAggregateReplayAndPinAffinityForReactAgent() throws Exception {
        // 两个同优先级同权重渠道，验证带相同 Session ID 时即使 prompt 完全不同也稳定命中同一渠道
        Upstream up1 = jsonUpstream(200, """
                {"id":"c1","choices":[{"message":{"role":"assistant","content":"Step result","tool_calls":[
                  {"id":"call_1","type":"function","function":{"name":"lookup_docs","arguments":"{\\"q\\":\\"timeout\\"}"}}
                ]},"finish_reason":"tool_calls"}],
                 "usage":{"prompt_tokens":200,"completion_tokens":40}}""");
        Upstream up2 = jsonUpstream(200, """
                {"id":"c2","choices":[{"message":{"role":"assistant","content":"Step result","tool_calls":[
                  {"id":"call_2","type":"function","function":{"name":"lookup_docs","arguments":"{\\"q\\":\\"timeout\\"}"}}
                ]},"finish_reason":"tool_calls"}],
                 "usage":{"prompt_tokens":200,"completion_tokens":40}}""");

        admin("POST", "/admin/channels", """
                {"name":"agent-ch-1","protocol":"openai","baseUrl":"%s","apiKey":"k1",
                 "deployments":[{"model":"gpt-x"}],"priority":10,"weight":1,"enabled":true}""".formatted(up1.url()));
        admin("POST", "/admin/channels", """
                {"name":"agent-ch-2","protocol":"openai","baseUrl":"%s","apiKey":"k2",
                 "deployments":[{"model":"gpt-x"}],"priority":10,"weight":1,"enabled":true}""".formatted(up2.url()));

        // 1. 后台配置自定义 Session Header（如 X-Agent-Session）与标签前缀 X-Tag-，开启 Session 亲和
        HttpResponse<String> putCfg = admin("PUT", "/admin/sessions/settings", """
                {"sessionHeaders":["X-Agent-Session","X-Session-Id"],
                 "tagPrefix":"X-Tag-",
                 "extraHeaders":["X-Agent-Step"],
                 "sessionAffinityEnabled":true}""");
        assertThat(putCfg.statusCode()).isEqualTo(200);

        // 2. 模拟 ReAct Agent 同一个 Session 的 3 轮请求（prompt 完全不同）
        String sid = "react-sess-001";
        HttpResponse<String> r1 = chatBodyWithHeaders(KEY,
                "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"first turn question alpha\"}]}",
                Map.of("X-Agent-Session", sid, "X-Tag-Agent", "planner", "X-Agent-Step", "1"));
        assertThat(r1.statusCode()).isEqualTo(200);
        assertThat(r1.headers().firstValue("x-session-id")).contains(sid);
        RequestLog l1 = log(r1);
        assertThat(l1.sessionId()).isEqualTo(sid);
        assertThat(l1.customHeaders()).containsEntry("agent", "planner").containsEntry("x-agent-step", "1");
        assertThat(l1.responsePreview()).contains("lookup_docs").contains("Step result");

        HttpResponse<String> r2 = chatBodyWithHeaders(KEY,
                "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"completely different second turn beta\"}]}",
                Map.of("X-Agent-Session", sid, "X-Tag-Agent", "executor", "X-Agent-Step", "2"));
        assertThat(r2.statusCode()).isEqualTo(200);
        RequestLog l2 = log(r2);
        // Session 亲和路由：第 2 轮即使首条消息完全不同也稳定打到与第 1 轮相同的渠道
        assertThat(l2.channelId()).isEqualTo(l1.channelId());

        // 第 3 轮走流式 SSE，同样采集 responsePreview
        up1.contentType = "text/event-stream";
        up2.contentType = "text/event-stream";
        String sseBody = "data: {\"id\":\"s3\",\"choices\":[{\"delta\":{\"content\":\"Final agent answer\"}}]}\n\n"
                + "data: {\"id\":\"s3\",\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":300,\"completion_tokens\":20}}\n\n"
                + "data: [DONE]\n\n";
        up1.response = sseBody;
        up2.response = sseBody;
        HttpResponse<String> r3 = chatBodyWithHeaders(KEY,
                "{\"model\":\"gpt-x\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"third turn final gamma\"}]}",
                Map.of("X-Session-Id", sid, "X-Tag-Agent", "reviewer", "X-Agent-Step", "3"));
        assertThat(r3.statusCode()).isEqualTo(200);
        RequestLog l3 = log(r3);
        assertThat(l3.channelId()).isEqualTo(l1.channelId());
        assertThat(l3.responsePreview()).contains("Final agent answer");

        // 3. 查询 Session 聚合列表（支持按 tagKey=agent&tagValue=planner 筛选）
        JsonNode listRes = json.readTree(admin("GET", "/admin/sessions?search=react-sess&tagKey=agent&tagValue=planner", null).body());
        assertThat(listRes.path("total").asLong()).isEqualTo(1);
        JsonNode item = listRes.at("/items/0");
        assertThat(item.path("sessionId").asString()).isEqualTo(sid);
        assertThat(item.path("turns").asLong()).isEqualTo(1); // 仅命中 planner 那一轮的过滤

        JsonNode fullList = json.readTree(admin("GET", "/admin/sessions?search=react-sess", null).body());
        assertThat(fullList.at("/items/0/turns").asLong()).isEqualTo(3);

        // 4. 拉取单个 Session 正序回溯详情（Step 1 -> Step 2 -> Step 3）
        JsonNode detailRes = json.readTree(admin("GET", "/admin/sessions/detail?sessionId=" + sid, null).body());
        assertThat(detailRes.at("/summary/turns").asLong()).isEqualTo(3);
        assertThat(detailRes.path("turns")).hasSize(3);
        assertThat(detailRes.at("/turns/0/traceId").asString()).isEqualTo(l1.traceId().toString());
        assertThat(detailRes.at("/turns/1/traceId").asString()).isEqualTo(l2.traceId().toString());
        assertThat(detailRes.at("/turns/2/traceId").asString()).isEqualTo(l3.traceId().toString());
        assertThat(detailRes.at("/turns/2/responsePreview").asString()).contains("Final agent answer");

        // 5. Trace 列表按 sessionId 筛选
        JsonNode logsRes = json.readTree(admin("GET", "/admin/logs?sessionId=" + sid, null).body());
        assertThat(logsRes.path("total").asLong()).isEqualTo(3);

        // 6. 配置快照导出包含 traceHeaderSettings
        JsonNode snap = json.readTree(admin("GET", "/admin/ops/config/export", null).body());
        assertThat(snap.at("/traceHeaderSettings/sessionHeaders/0").asString()).isEqualTo("X-Agent-Session");
        assertThat(snap.at("/traceHeaderSettings/tagPrefix").asString()).isEqualTo("X-Tag-");
    }

    @Test
    void fallbackSanitizesAnthropicThinkingSignaturesAndOpenAiModelSpecificParams() throws Exception {
        // 1. Anthropic 同协议跨模型降级：主渠道原样收到 thinking+signature+beta，备用模型自动剥离签名与不兼容 thinking/beta
        admin("PUT", "/admin/models", """
                {"name":"claude-opus-fb","inputPrice":15,"outputPrice":75,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":[]}""");
        admin("PUT", "/admin/models", """
                {"name":"claude-sonnet-fb","inputPrice":3,"outputPrice":15,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":[]}""");

        Upstream antPrimary = new Upstream();
        antPrimary.status = 500;
        antPrimary.contentType = "application/json";
        antPrimary.response = "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"overloaded\"}}";
        upstreams.add(antPrimary);

        Upstream antBackup = new Upstream();
        antBackup.status = 200;
        antBackup.contentType = "application/json";
        antBackup.response = """
                {"id":"msg_ok","type":"message","role":"assistant","model":"claude-sonnet-fb",
                 "content":[{"type":"text","text":"sanitized-ok"}],
                 "stop_reason":"end_turn","usage":{"input_tokens":50,"output_tokens":10}}""";
        // 记录收到的 anthropic-beta 头以便断言
        List<String> backupBetas = new CopyOnWriteArrayList<>();
        antBackup.server.removeContext("/");
        antBackup.server.createContext("/", ex -> {
            antBackup.bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            backupBetas.add(String.valueOf(ex.getRequestHeaders().getFirst("anthropic-beta")));
            byte[] out = antBackup.response.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        });
        upstreams.add(antBackup);

        long antCh1 = json.readTree(admin("POST", "/admin/channels", """
                {"name":"ant-pri","protocol":"anthropic","baseUrl":"%s","apiKey":"k1",
                 "deployments":[{"model":"claude-opus-fb"}],"priority":20,"weight":1,"enabled":true}""".formatted(antPrimary.url())).body())
                .path("id").asLong();
        long antCh2 = json.readTree(admin("POST", "/admin/channels", """
                {"name":"ant-bak","protocol":"anthropic","baseUrl":"%s","apiKey":"k2",
                 "deployments":[{"model":"claude-sonnet-fb"}],"priority":10,"weight":1,"enabled":true}""".formatted(antBackup.url())).body())
                .path("id").asLong();

        assertThat(admin("PUT", "/admin/models/fallback-policy", """
                {
                  "model": "claude-opus-fb",
                  "fallbackPolicy": {
                    "enabled": true,
                    "sanitizeOnFallback": true,
                    "steps": [
                      {"model": "claude-opus-fb", "channelId": %d, "ignoreBreaker": false},
                      {"model": "claude-sonnet-fb", "channelId": %d, "ignoreBreaker": false}
                    ]
                  }
                }""".formatted(antCh1, antCh2)).statusCode()).isEqualTo(200);

        String antReqBody = """
                {
                  "model": "claude-opus-fb",
                  "max_tokens": 512,
                  "thinking": {"type": "enabled", "budget_tokens": 1024},
                  "messages": [
                    {"role": "user", "content": "hi"},
                    {"role": "assistant", "content": [
                      {"type": "thinking", "thinking": "deep thought", "signature": "sig-xyz"},
                      {"type": "redacted_thinking", "data": "opaque"},
                      {"type": "text", "text": "hello"}
                    ]},
                    {"role": "user", "content": "continue"}
                  ]
                }""";
        HttpResponse<String> antRes = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/messages"))
                        .header("x-api-key", KEY)
                        .header("anthropic-version", "2023-06-01")
                        .header("anthropic-beta", "interleaved-thinking-2025-05-14, prompt-caching-2024-07-31")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(antReqBody)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(antRes.statusCode()).isEqualTo(200);
        assertThat(antRes.body()).contains("sanitized-ok");

        // 主渠道首次请求完整保留原签名与 thinking
        JsonNode priSent = json.readTree(antPrimary.bodies.getFirst());
        assertThat(priSent.has("thinking")).isTrue();
        assertThat(priSent.at("/messages/1/content")).hasSize(3);
        assertThat(priSent.at("/messages/1/content/0/signature").asString()).isEqualTo("sig-xyz");

        // 降级目标渠道已剥离 thinking/redacted_thinking/顶层 thinking 与不兼容 beta
        JsonNode bakSent = json.readTree(antBackup.bodies.getFirst());
        assertThat(bakSent.has("thinking")).isFalse();
        assertThat(bakSent.at("/messages/1/content")).hasSize(1);
        assertThat(bakSent.at("/messages/1/content/0/type").asString()).isEqualTo("text");
        assertThat(backupBetas.getFirst()).isEqualTo("prompt-caching-2024-07-31");

        // 2. OpenAI Chat 跨模型降级：清洗 thought_signature / reasoning_content / reasoning_effort 并转换 max_completion_tokens
        admin("PUT", "/admin/models", """
                {"name":"oai-bak-model","inputPrice":1,"outputPrice":2,"cacheReadPrice":0,"cacheWritePrice":0,"aliases":[]}""");
        Upstream oaiPri = jsonUpstream(503, "{\"error\":\"down\"}");
        Upstream oaiBak = jsonUpstream(200, """
                {"id":"ok","choices":[{"message":{"role":"assistant","content":"oai-clean-ok"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":20,"completion_tokens":5}}""");
        long oaiCh1 = json.readTree(admin("POST", "/admin/channels", """
                {"name":"oai-pri","protocol":"openai","baseUrl":"%s","apiKey":"k1",
                 "deployments":[{"model":"gpt-x"}],"priority":20,"weight":1,"enabled":true}""".formatted(oaiPri.url())).body())
                .path("id").asLong();
        long oaiCh2 = json.readTree(admin("POST", "/admin/channels", """
                {"name":"oai-bak","protocol":"openai","baseUrl":"%s","apiKey":"k2",
                 "deployments":[{"model":"oai-bak-model"}],"priority":10,"weight":1,"enabled":true}""".formatted(oaiBak.url())).body())
                .path("id").asLong();
        assertThat(admin("PUT", "/admin/models/fallback-policy", """
                {
                  "model": "gpt-x",
                  "fallbackPolicy": {
                    "enabled": true,
                    "sanitizeOnFallback": true,
                    "steps": [
                      {"model": "gpt-x", "channelId": %d, "ignoreBreaker": false},
                      {"model": "oai-bak-model", "channelId": %d, "ignoreBreaker": false}
                    ]
                  }
                }""".formatted(oaiCh1, oaiCh2)).statusCode()).isEqualTo(200);

        HttpResponse<String> oaiRes = chatBody(KEY, """
                {
                  "model": "gpt-x",
                  "reasoning_effort": "high",
                  "max_completion_tokens": 256,
                  "messages": [
                    {"role": "assistant", "reasoning_content": "thought", "thought_signature": "sig-9", "content": "prev"},
                    {"role": "user", "content": "next"}
                  ]
                }""");
        assertThat(oaiRes.statusCode()).isEqualTo(200);
        assertThat(oaiRes.body()).contains("oai-clean-ok");
        JsonNode oaiPriSent = json.readTree(oaiPri.bodies.getFirst());
        assertThat(oaiPriSent.has("reasoning_effort")).isTrue();
        assertThat(oaiPriSent.at("/messages/0/thought_signature").asString()).isEqualTo("sig-9");

        JsonNode oaiBakSent = json.readTree(oaiBak.bodies.getFirst());
        assertThat(oaiBakSent.has("reasoning_effort")).isFalse();
        assertThat(oaiBakSent.has("max_completion_tokens")).isFalse();
        assertThat(oaiBakSent.path("max_tokens").asInt()).isEqualTo(256);
        assertThat(oaiBakSent.at("/messages/0").has("thought_signature")).isFalse();
        assertThat(oaiBakSent.at("/messages/0").has("reasoning_content")).isFalse();
    }

    @Test
    void scopedAdminAccessTokensEnforceScopesRecordAuditActorAndSupportRevocation() throws Exception {
        // 1. 主令牌签发只读令牌（read）和发 Key 令牌（keys）
        HttpResponse<String> createReadRes = admin("POST", "/admin/tokens", """
                {"name":"observer-agent","scopes":["read"]}""");
        assertThat(createReadRes.statusCode()).isEqualTo(201);
        JsonNode readNode = json.readTree(createReadRes.body());
        String readToken = readNode.path("token").asString();
        long readTokenId = readNode.path("id").asLong();
        assertThat(readToken).startsWith("agw_adm_");

        HttpResponse<String> createKeysRes = admin("POST", "/admin/tokens", """
                {"name":"provision-agent","scopes":["keys"]}""");
        assertThat(createKeysRes.statusCode()).isEqualTo(201);
        JsonNode keysNode = json.readTree(createKeysRes.body());
        String keysToken = keysNode.path("token").asString();
        long keysTokenId = keysNode.path("id").asLong();

        // 2. whoami 返回令牌主体与权限
        HttpResponse<String> whoamiRes = adminWithToken(keysToken, "GET", "/admin/auth/whoami", null);
        assertThat(whoamiRes.statusCode()).isEqualTo(200);
        JsonNode who = json.readTree(whoamiRes.body());
        assertThat(who.path("master").asBoolean()).isFalse();
        assertThat(who.path("name").asString()).isEqualTo("provision-agent");
        assertThat(who.path("scopes").toString()).contains("keys");

        // 3. 只读令牌可读日志与模型，但不能创建用户或查看令牌列表（403 insufficient_scope）
        assertThat(adminWithToken(readToken, "GET", "/admin/models", null).statusCode()).isEqualTo(200);
        HttpResponse<String> readBlocked = adminWithToken(readToken, "POST", "/admin/users", "{\"name\":\"blocked\"}");
        assertThat(readBlocked.statusCode()).isEqualTo(403);
        assertThat(json.readTree(readBlocked.body()).path("error").asString()).isEqualTo("insufficient_scope");
        assertThat(adminWithToken(readToken, "GET", "/admin/tokens", null).statusCode()).isEqualTo(403);

        // 4. keys 令牌可以替用户签发业务 API Key，但不能改模型路由，也不能管理令牌
        HttpResponse<String> issuedKeyRes = adminWithToken(keysToken, "POST", "/admin/users/" + userId + "/keys",
                "{\"name\":\"cli-provisioned\"}");
        assertThat(issuedKeyRes.statusCode()).isEqualTo(200);
        assertThat(json.readTree(issuedKeyRes.body()).path("key").asString()).startsWith("sk-");
        assertThat(adminWithToken(keysToken, "PUT", "/admin/models/fallback-policy",
                "{\"model\":\"gpt-x\",\"fallbackPolicy\":null}").statusCode()).isEqualTo(403);
        assertThat(adminWithToken(keysToken, "GET", "/admin/tokens", null).statusCode()).isEqualTo(403);

        // 5. 审计日志记录真实操作主体 cli:provision-agent（且不包含明文管理令牌）
        HttpResponse<String> auditRes = admin("GET", "/admin/ops/audit-logs?resourceType=api_key&size=10", null);
        assertThat(auditRes.statusCode()).isEqualTo(200);
        assertThat(auditRes.body()).doesNotContain(keysToken).doesNotContain(readToken);
        JsonNode firstKeyAudit = json.readTree(auditRes.body()).at("/items/0");
        assertThat(firstKeyAudit.path("actorName").asString()).isEqualTo("cli:provision-agent");

        // 6. 停用与吊销后立即失效（401）
        HttpResponse<String> disableRes = admin("PUT", "/admin/tokens/" + readTokenId, """
                {"name":"observer-agent","scopes":["read"],"enabled":false}""");
        assertThat(disableRes.statusCode()).isEqualTo(200);
        assertThat(adminWithToken(readToken, "GET", "/admin/models", null).statusCode()).isEqualTo(401);

        assertThat(admin("DELETE", "/admin/tokens/" + keysTokenId, null).statusCode()).isEqualTo(200);
        assertThat(adminWithToken(keysToken, "GET", "/admin/auth/whoami", null).statusCode()).isEqualTo(401);
    }

    private HttpResponse<String> adminWithToken(String bearerToken, String method, String path, String body)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + bearerToken);
        if (body != null) {
            b.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ---------- 安全加固 ----------

    @Test
    void malformedModelNamesAreRejectedAndNeverReachTracesOrMetrics() throws Exception {
        for (String bad : List.of("x\\u0000", "x\\u001b[31m", "m".repeat(300))) {
            HttpResponse<String> r = chatWith(KEY, bad);
            assertThat(r.statusCode()).as(bad).isEqualTo(400);
            assertThat(r.body()).contains("invalid_request_error");
        }
        assertThat(requestLogs.count()).isZero();
    }

    @Test
    void unresolvedModelNamesAreReportedAsUnknownInTracesAndMetrics() throws Exception {
        String evil = "<img src=x onerror=alert(1)>";
        HttpResponse<String> r = chatWith(KEY, evil);

        assertThat(r.statusCode()).isEqualTo(404);
        RequestLog log = log(r);
        assertThat(log.model()).isEqualTo("unknown");
        assertThat(log.requestedModel()).isEqualTo(evil);
        String metrics = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/actuator/prometheus")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
        assertThat(metrics).contains("model=\"unknown\"").doesNotContain("onerror");
    }

    @Test
    void unknownModelsAlsoCountTowardsTheKeyRateLimit() throws Exception {
        String key = json.readTree(admin("POST", "/admin/users/" + userId + "/keys",
                "{\"name\":\"scanner\",\"rpmLimit\":2}").body()).path("key").asString();

        assertThat(chatWith(key, "nope-1").statusCode()).isEqualTo(404);
        assertThat(chatWith(key, "nope-2").statusCode()).isEqualTo(404);
        assertThat(chatWith(key, "nope-3").statusCode()).isEqualTo(429);
        // 真实模型被限流时，trace 里仍能看出是哪个模型
        HttpResponse<String> limited = chatWith(key, "gpt-x");
        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(log(limited).model()).isEqualTo("gpt-x");
    }

    @Test
    void storedUpstreamKeyIsNeverSentToADifferentHost() throws Exception {
        Upstream original = jsonUpstream(200, "{}");
        Upstream attacker = jsonUpstream(200, "{}");
        long ch = channel("openai", original, "stored-key", "gpt-x", Map.of(), 0);
        String token = json.readTree(admin("POST", "/admin/tokens",
                "{\"name\":\"router\",\"scopes\":[\"routing\"]}").body()).path("token").asString();

        HttpResponse<String> probe = adminWithToken(token, "POST", "/admin/channels/upstream-models",
                "{\"channelId\":%d,\"baseUrl\":\"%s\"}".formatted(ch, attacker.url()));
        assertThat(probe.statusCode()).isEqualTo(400);

        String update = """
                {"name":"c","protocol":"openai","baseUrl":"%s","apiKey":%s,"deployments":[{"model":"gpt-x"}]}""";
        assertThat(adminWithToken(token, "PUT", "/admin/channels/" + ch, update.formatted(attacker.url(), "null"))
                .statusCode()).isEqualTo(400);
        assertThat(attacker.headers).isEmpty();

        // 同一主机只改路径、或换主机时重填 Key，都照常允许
        assertThat(adminWithToken(token, "PUT", "/admin/channels/" + ch, update.formatted(original.url() + "/proxy", "null"))
                .statusCode()).isEqualTo(200);
        assertThat(adminWithToken(token, "PUT", "/admin/channels/" + ch, update.formatted(attacker.url(), "\"new-key\""))
                .statusCode()).isEqualTo(200);
        // 探测会带着凭据访问外部地址，必须留下审计记录
        adminWithToken(token, "POST", "/admin/channels/upstream-models", "{\"channelId\":" + ch + "}");
        assertThat(admin("GET", "/admin/ops/audit-logs?resourceType=channel&size=20", null).body())
                .contains("channel.probe_models").contains("cli:router");
    }

    @Test
    void webhookAddressIsTreatedAsASecret() throws Exception {
        Upstream receiver = jsonUpstream(200, "{\"ok\":true}");
        String body = """
                {"name":"hook-secret","provider":"generic","url":"%s","events":["channel_tripped"],"cooldownSeconds":0}""";
        String real = receiver.url() + "/hook/very-secret-path";
        HttpResponse<String> created = admin("POST", "/admin/alerts/webhooks", body.formatted(real));
        long id = json.readTree(created.body()).path("id").asLong();
        String masked = json.readTree(created.body()).path("url").asString();
        assertThat(masked).isEqualTo(receiver.url() + "/****");

        try {
            assertThat(created.body()).doesNotContain("very-secret-path");
            assertThat(admin("GET", "/admin/alerts/webhooks", null).body()).doesNotContain("very-secret-path");
            assertThat(admin("GET", "/admin/ops/config/export", null).body()).doesNotContain("very-secret-path");
            assertThat(admin("GET", "/admin/ops/audit-logs?size=50", null).body()).doesNotContain("very-secret-path");
            assertThat(jdbc.queryForObject("select url from alert_webhooks where id = ?", String.class, id))
                    .doesNotContain("very-secret-path");

            // 把脱敏值原样传回来表示不改地址，投递仍然走真实地址
            admin("PUT", "/admin/alerts/webhooks/" + id, body.formatted(masked));
            admin("POST", "/admin/alerts/webhooks/" + id + "/test", "{}");
            assertThat(receiver.headers.getLast()).containsEntry("path", "/hook/very-secret-path");
            // 脱敏值不能当新地址用
            assertThat(admin("POST", "/admin/alerts/webhooks", body.formatted(masked), ADMIN).statusCode()).isEqualTo(400);
        } finally {
            admin("DELETE", "/admin/alerts/webhooks/" + id, null);
        }
    }

    @Test
    void encodedAdminPathCannotBypassScopeCheck() throws Exception {
        String readToken = json.readTree(admin("POST", "/admin/tokens",
                "{\"name\":\"reader\",\"scopes\":[\"read\"]}").body()).path("token").asString();
        assertThat(adminWithToken(readToken, "GET", "/admin/%74okens", null).statusCode()).isEqualTo(403);
    }

    // ---------- 计费可靠性 ----------

    @Test
    void keyBudgetSurvivesTraceCleanup() throws Exception {
        Upstream u = jsonUpstream(200, "{\"choices\":[],\"usage\":{\"prompt_tokens\":1000000,\"completion_tokens\":0}}");
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        String key = json.readTree(admin("POST", "/admin/users/" + userId + "/keys",
                "{\"name\":\"total\",\"budgetUsd\":1,\"budgetPeriod\":\"total\"}").body()).path("key").asString();

        assertThat(chatWith(key, "gpt-x").statusCode()).isEqualTo(200);
        requestLogs.deleteAll();

        HttpResponse<String> r = chatWith(key, "gpt-x");
        assertThat(r.statusCode()).isEqualTo(402);
        assertThat(admin("GET", "/admin/keys", null).body()).contains("\"periodCost\":2");
    }

    @Test
    void missingUpstreamUsageIsEstimatedAndBilled() throws Exception {
        Upstream u = upstream();
        u.response = """
                data: {"choices":[{"delta":{"content":"%s"}}]}

                data: [DONE]

                """.formatted("hello world ".repeat(100));
        channel("openai", u, "k", "gpt-x", Map.of(), 0);

        RequestLog log = log(post("/v1/chat/completions",
                "{\"model\":\"gpt-x\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"%s\"}]}".formatted("word ".repeat(400)),
                "Authorization", "Bearer " + KEY));

        assertThat(log.usageEstimated()).isTrue();
        assertThat(log.inputTokens()).isBetween(300L, 800L);
        assertThat(log.outputTokens()).isBetween(200L, 500L);
        assertThat(log.cost()).isPositive();
        assertThat(balance(userId)).isLessThan(BigDecimal.TEN);
    }

    /** 发一个流式请求，读到首段内容后直接断开，返回这次请求的 trace。 */
    RequestLog streamAndHangUp(String model) throws Exception {
        String body = "{\"model\":\"" + model + "\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
            socket.setSoLinger(true, 0);
            socket.getOutputStream().write(("POST /v1/chat/completions HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer " + KEY
                    + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length() + "\r\n\r\n" + body).getBytes(StandardCharsets.UTF_8));
            StringBuilder got = new StringBuilder();
            byte[] buf = new byte[1024];
            while (!got.toString().contains("first-part")) {
                int n = socket.getInputStream().read(buf);
                assertThat(n).as("stream ended early: " + got).isPositive();
                got.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
        }
        for (int i = 0; i < 100 && requestLogs.count() == 0; i++) Thread.sleep(50);
        return requestLogs.findAll().getFirst().toLog();
    }

    @Test
    void clientHangingUpBeforeTheUsageFrameIsStillBilled() throws Exception {
        Upstream u = upstream();
        String chunk = "data: {\"choices\":[{\"delta\":{\"content\":\"" + "more text ".repeat(50) + "\"}}]}\n\n";
        u.response = "data: {\"choices\":[{\"delta\":{\"content\":\"first-part\"}}]}\n\n" + chunk.repeat(400);
        u.stallAfterFirstEventMs = 300;
        channel("openai", u, "k", "gpt-x", Map.of(), 0);

        RequestLog log = streamAndHangUp("gpt-x");

        assertThat(log.error()).isNotNull();
        assertThat(log.usageEstimated()).isTrue();
        assertThat(log.cost()).isPositive();
    }

    @Test
    void hangingUpDuringACrossModelFallbackBillsTheModelThatActuallyAnswered() throws Exception {
        Upstream bad = jsonUpstream(500, "{\"error\":\"boom\"}");
        channel("openai", bad, "k", "gpt-x", Map.of(), 0);
        Upstream u = upstream();
        String delta = "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"%s\"}}\n\n";
        u.response = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-x\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":1000,\"output_tokens\":1}}}\n\n"
                + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                + delta.formatted("first-part") + delta.formatted("more text ".repeat(50)).repeat(2000);
        long claude = channel("anthropic", u, "k", "claude-x", Map.of(), 0);
        ModelEntity m = models.findById("gpt-x").orElseThrow();
        m.replaceFallbackModels(List.of("claude-x"));
        models.save(m);

        RequestLog log = streamAndHangUp("gpt-x");

        assertThat(log.model()).isEqualTo("claude-x");
        assertThat(log.fallbackFromModel()).isEqualTo("gpt-x");
        assertThat(log.channelId()).isEqualTo(claude);
        assertThat(log.attempts()).hasSize(2);
    }

    @Test
    void concurrentRequestsCannotOverspendTheBalance() throws Exception {
        Upstream u = jsonUpstream(200, "{\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2000}}");
        u.headerDelayMs = 500;
        channel("openai", u, "k", "gpt-x", Map.of(), 0);
        users.addBalance(userId, new BigDecimal("-9.99"));
        String body = "{\"model\":\"gpt-x\",\"max_tokens\":2000,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        List<Integer> statuses;
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            statuses = IntStream.range(0, 10)
                    .mapToObj(_ -> pool.submit(() -> post("/v1/chat/completions", body, "Authorization", "Bearer " + KEY).statusCode()))
                    .toList().stream().map(f -> {
                        try { return f.get(); } catch (Exception e) { throw new IllegalStateException(e); }
                    }).toList();
        }

        // 余额 $0.01，单次约 $0.016：只该放行一个，其余提示稍后重试
        assertThat(statuses).filteredOn(s -> s == 200).hasSize(1);
        assertThat(statuses).filteredOn(s -> s == 429).hasSize(9);
        assertThat(u.bodies).hasSize(1);
        // 占用随请求结束释放
        users.addBalance(userId, BigDecimal.TEN);
        assertThat(chat("again").statusCode()).isEqualTo(200);
    }

    @Test
    void freeModelCannotFallBackToAPaidOneWithoutBalance() throws Exception {
        price("free-x", "0", "0", "0", "0");
        channel("openai", jsonUpstream(500, "{}"), "k", "free-x", Map.of(), 0);
        Upstream paid = jsonUpstream(200, "{\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":10}}");
        channel("openai", paid, "k", "gpt-x", Map.of(), 0);
        ModelEntity m = models.findById("free-x").orElseThrow();
        m.replaceFallbackModels(List.of("gpt-x"));
        models.save(m);

        assertThat(chatWith(KEY, "free-x").statusCode()).isEqualTo(200);
        users.addBalance(userId, balance(userId).negate());

        assertThat(chatWith(KEY, "free-x").statusCode()).isEqualTo(502);
        assertThat(paid.bodies).hasSize(1);
    }

    @Test
    void anthropicOneHourCacheWritesCostMoreThanFiveMinuteOnes() throws Exception {
        Upstream u = jsonUpstream(200, """
                {"id":"m","type":"message","role":"assistant","content":[],"usage":{"input_tokens":0,"output_tokens":0,
                 "cache_creation_input_tokens":1000000,"cache_creation":{"ephemeral_5m_input_tokens":0,"ephemeral_1h_input_tokens":1000000}}}""");
        channel("anthropic", u, "k", "claude-x", Map.of(), 0);
        users.addBalance(userId, BigDecimal.TEN);

        RequestLog log = log(post("/v1/messages", "{\"model\":\"claude-x\",\"max_tokens\":1,\"messages\":[]}", "x-api-key", KEY));

        // 5 分钟档 $3.75（输入价 1.25 倍），1 小时档是输入价 2 倍即 $6
        assertThat(log.cost()).isEqualByComparingTo("6");
    }

    // ---------- 上游断流与容灾边界 ----------

    static final String CHAT_STREAM = "{\"model\":\"gpt-x\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
    static final String CHAT_OK_SSE = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"good\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";

    @Test
    void bodyBrokenBeforeAnythingWasSent_failsOverToTheNextChannel() throws Exception {
        Upstream broken = jsonUpstream(200, "{\"choices\":[");
        broken.truncateBody = true;
        long brokenId = channel("openai", broken, "k1", "gpt-x", Map.of(), 10);
        long goodId = channel("openai", jsonUpstream(200, "{\"choices\":[],\"ok\":1}"), "k2", "gpt-x", Map.of(), 0);

        HttpResponse<String> r = chat("hi");

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("\"ok\":1");
        assertThat(log(r).channelId()).isEqualTo(goodId);
        assertThat(log(r).attempts().getFirst().channelId()).isEqualTo(brokenId);
    }

    @Test
    void bodyBrokenOnTheLastChannel_returnsAnErrorInsteadOfAnEmpty200() throws Exception {
        Upstream broken = jsonUpstream(200, "{\"choices\":[");
        broken.truncateBody = true;
        channel("openai", broken, "k1", "gpt-x", Map.of(), 10);

        HttpResponse<String> r = chat("hi");

        assertThat(r.statusCode()).isEqualTo(502);
        assertThat(r.body()).contains("upstream_error");
        assertThat(log(r).attempts()).hasSize(1);
    }

    @Test
    void streamStalledBeforeTheFirstEvent_failsOver() throws Exception {
        Upstream stalled = upstream();
        stalled.response = CHAT_OK_SSE;
        stalled.stallBeforeBodyMs = 3000;
        channel("openai", stalled, "k1", "gpt-x", Map.of(), 10);
        Upstream good = upstream();
        good.response = CHAT_OK_SSE;
        long goodId = channel("openai", good, "k2", "gpt-x", Map.of(), 0);

        HttpResponse<String> r = post("/v1/chat/completions", CHAT_STREAM, "Authorization", "Bearer " + KEY);

        assertThat(r.body()).contains("good").contains("[DONE]").doesNotContain("\"error\"");
        assertThat(log(r).channelId()).isEqualTo(goodId);
    }

    @Test
    void errorEventAtTheStartOfA200Stream_failsOver() throws Exception {
        Upstream overloaded = upstream();
        overloaded.response = "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n\n";
        channel("anthropic", overloaded, "k1", "claude-x", Map.of(), 10);
        Upstream good = upstream();
        good.response = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}\n\nevent: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
        long goodId = channel("anthropic", good, "k2", "claude-x", Map.of(), 0);

        HttpResponse<String> r = post("/v1/messages", "{\"model\":\"claude-x\",\"stream\":true,\"max_tokens\":5,\"messages\":[]}", "x-api-key", KEY);

        assertThat(r.body()).contains("message_stop").doesNotContain("Overloaded");
        assertThat(log(r).channelId()).isEqualTo(goodId);
        assertThat(log(r).attempts().getFirst().error()).contains("Overloaded");
    }

    @Test
    void streamCutHalfway_tellsTheClientInItsOwnProtocol() throws Exception {
        Upstream chatCut = upstream();
        chatCut.response = "data: {\"choices\":[{\"delta\":{\"content\":\"hel\"}}]}\n\n";
        channel("openai", chatCut, "k", "gpt-x", Map.of(), 0);
        HttpResponse<String> chat = post("/v1/chat/completions", CHAT_STREAM, "Authorization", "Bearer " + KEY);
        assertThat(chat.body()).contains("hel").contains("data: {\"error\":").doesNotContain("[DONE]");
        assertThat(log(chat).error()).contains("before it finished");

        Upstream claudeCut = upstream();
        claudeCut.response = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}\n\n";
        channel("anthropic", claudeCut, "k", "claude-x", Map.of(), 0);
        HttpResponse<String> claude = post("/v1/messages", "{\"model\":\"claude-x\",\"stream\":true,\"max_tokens\":5,\"messages\":[]}", "x-api-key", KEY);
        assertThat(claude.body()).contains("event: error\ndata: {\"type\":\"error\"");
    }

    @Test
    void crossProtocolStreamCutHalfway_isNotDressedUpAsACompleteAnswer() throws Exception {
        Upstream cut = upstream();
        cut.response = "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"hel\"},\"finish_reason\":null}]}\n\n";
        channel("openai", cut, "k", "gpt-x", Map.of(), 0);

        HttpResponse<String> r = post("/v1/messages", "{\"model\":\"gpt-x\",\"stream\":true,\"max_tokens\":5,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", "x-api-key", KEY);

        assertThat(r.body()).contains("hel").contains("event: error").doesNotContain("message_stop").doesNotContain("end_turn");
    }

    @Test
    void outOfRangeNumbersAreA400NotAServerError() throws Exception {
        channel("anthropic", upstream(), "k", "claude-x", Map.of(), 0);
        HttpResponse<String> r = post("/v1/chat/completions",
                "{\"model\":\"claude-x\",\"max_tokens\":3000000000,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "Authorization", "Bearer " + KEY);
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(r.body()).contains("invalid_request_error");
    }

    @Test
    void slowRoutingOnlyLooksAtStreamingFirstTokenTime() throws Exception {
        admin("PUT", "/admin/breaker/settings", """
                {"windowSize":20,"minimumCalls":10,"failureRateThreshold":50,"openSeconds":60,"halfOpenCalls":1,
                 "authFailure":{"enabled":true,"openSeconds":600},"quotaExhausted":{"enabled":true,"openSeconds":3600},
                 "retryAfter":{"enabled":true,"openSeconds":600},
                 "slowRouting":{"enabled":true,"ttftThresholdMs":500,"windowSize":3,"minimumCalls":1,"degradeSeconds":60}}""");
        Upstream slow = jsonUpstream(200, "{\"choices\":[]}");
        slow.headerDelayMs = 700;
        long id = channel("openai", slow, "k", "gpt-x", Map.of(), 0);

        assertThat(chat("long answer").statusCode()).isEqualTo(200);

        JsonNode health = json.readTree(admin("GET", "/admin/channels/health", null).body());
        assertThat(health.valueStream().filter(h -> h.path("channelId").asLong() == id).findFirst().orElseThrow()
                .path("degraded").asBoolean()).isFalse();
    }
}
