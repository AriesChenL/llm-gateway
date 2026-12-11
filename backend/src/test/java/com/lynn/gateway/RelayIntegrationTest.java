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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"gateway.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                "gateway.admin-token=" + RelayIntegrationTest.ADMIN})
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

    /** A fake upstream that records what it received and answers with a canned response. */
    static class Upstream {
        final HttpServer server;
        final List<String> bodies = new CopyOnWriteArrayList<>();
        final List<Map<String, String>> headers = new CopyOnWriteArrayList<>();
        volatile int status = 200;
        volatile String contentType = "text/event-stream";
        volatile String response = "";

        Upstream() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        void handle(HttpExchange ex) throws IOException {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            headers.add(Map.of(
                    "path", ex.getRequestURI().getPath(),
                    "authorization", String.valueOf(ex.getRequestHeaders().getFirst("Authorization")),
                    "x-api-key", String.valueOf(ex.getRequestHeaders().getFirst("x-api-key"))));
            byte[] out = response.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", contentType);
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired SecretBox secrets;
    @Autowired JsonMapper json;

    final HttpClient client = HttpClient.newHttpClient();
    final List<Upstream> upstreams = new CopyOnWriteArrayList<>();
    static final String KEY = "sk-test-123";
    static final String ADMIN = "admin-token-for-tests";
    long userId;

    @BeforeEach
    void seed() {
        jdbc.sql("truncate request_logs, channels, api_keys, users, models restart identity cascade").update();
        userId = jdbc.sql("insert into users(name, balance) values ('u', 10) returning id").query(Long.class).single();
        jdbc.sql("""
                insert into models values ('gpt-x', 2, 8, 0.5, 2.5), ('claude-x', 3, 15, 0.3, 3.75), ('nobody', 1, 1, 1, 1)""")
                .update();
        jdbc.sql("insert into api_keys(user_id, key_hash) values (:u, :h)")
                .param("u", userId).param("h", Store.sha256Hex(KEY)).update();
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

    long channel(String protocol, Upstream u, String upstreamKey, String models, String modelMap, int priority) {
        return jdbc.sql("""
                        insert into channels(name, protocol, base_url, api_key, models, model_map, priority)
                        values ('c', :p, :url, :k, cast(:m as text[]), cast(:mm as jsonb), :prio) returning id""")
                .param("p", protocol).param("url", u.url() + "/").param("k", secrets.encrypt(upstreamKey))
                .param("m", models).param("mm", modelMap).param("prio", priority)
                .query(Long.class).single();
    }

    HttpResponse<String> post(String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    Map<String, Object> log(HttpResponse<?> r) {
        String traceId = r.headers().firstValue("x-trace-id").orElseThrow();
        return jdbc.sql("select * from request_logs where trace_id = cast(:id as uuid)")
                .param("id", traceId).query().singleRow();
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
        long ch = channel("openai", u, "up-key-1", "{gpt-x}", "{\"gpt-x\":\"gpt-real\"}", 0);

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

        Map<String, Object> log = log(r);
        assertThat(log).containsEntry("channel_id", ch).containsEntry("status_code", 200)
                .containsEntry("upstream_model", "gpt-real")
                .containsEntry("input_tokens", 200L).containsEntry("cache_read_tokens", 800L)
                .containsEntry("output_tokens", 20L);
        assertThat(log.get("ttft_ms")).isNotNull();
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
        channel("anthropic", u, "up-key-a", "{claude-x}", "{}", 0);

        HttpResponse<String> r = post("/v1/messages",
                "{\"model\":\"claude-x\",\"stream\":true,\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "x-api-key", KEY, "anthropic-version", "2023-06-01");

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo(u.response);
        assertThat(u.headers.getFirst()).containsEntry("x-api-key", "up-key-a").containsEntry("path", "/v1/messages");
        assertThat(log(r)).containsEntry("input_tokens", 5L).containsEntry("cache_write_tokens", 100L)
                .containsEntry("cache_read_tokens", 900L).containsEntry("output_tokens", 42L);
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
        long badId = channel("openai", bad, "k1", "{gpt-x}", "{}", 10);
        long goodId = channel("openai", good, "k2", "{gpt-x}", "{}", 0);

        HttpResponse<String> r = post("/v1/chat/completions",
                "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "Authorization", "Bearer " + KEY);

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo(good.response);
        Map<String, Object> log = log(r);
        assertThat(log).containsEntry("channel_id", goodId).containsEntry("input_tokens", 10L);
        JsonNode attempts = json.readTree(log.get("attempts").toString());
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).path("channelId").asLong()).isEqualTo(badId);
        assertThat(attempts.get(0).path("status").asInt()).isEqualTo(500);
        assertThat(attempts.get(1).path("channelId").asLong()).isEqualTo(goodId);
    }

    @Test
    void upstream4xx_isPassedThroughWithoutFailover() throws Exception {
        Upstream first = upstream();
        first.status = 400;
        first.contentType = "application/json";
        first.response = "{\"error\":{\"message\":\"bad param\"}}";
        Upstream second = upstream();
        channel("openai", first, "k1", "{gpt-x}", "{}", 10);
        channel("openai", second, "k2", "{gpt-x}", "{}", 0);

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
        channel("openai", a, "ka", "{gpt-x}", "{}", 0);
        channel("openai", b, "kb", "{gpt-x}", "{}", 0);

        Set<Object> channelsForOneConversation = ConcurrentHashMap.newKeySet();
        String turn1 = "[{\"role\":\"user\",\"content\":\"conv-A\"}]";
        String turn2 = "[{\"role\":\"user\",\"content\":\"conv-A\"},{\"role\":\"assistant\",\"content\":\"x\"},{\"role\":\"user\",\"content\":\"more\"}]";
        for (String messages : List.of(turn1, turn2, turn2)) {
            var r = post("/v1/chat/completions", "{\"model\":\"gpt-x\",\"messages\":" + messages + "}",
                    "Authorization", "Bearer " + KEY);
            channelsForOneConversation.add(log(r).get("channel_id"));
        }
        assertThat(channelsForOneConversation).hasSize(1);

        Set<Object> spread = IntStream.range(0, 30).mapToObj(i -> {
            try {
                var r = post("/v1/chat/completions",
                        "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"conv-" + i + "\"}]}",
                        "Authorization", "Bearer " + KEY);
                return log(r).get("channel_id");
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
        channel("openai", u, "k", "{gpt-x}", "{}", 0);
        String image = "A".repeat(8 * 1024 * 1024);
        String body = "{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"image_url\","
                + "\"image_url\":{\"url\":\"data:image/png;base64," + image + "\"}}]}]}";

        assertThat(post("/v1/chat/completions", body, "Authorization", "Bearer " + KEY).statusCode()).isEqualTo(200);
        assertThat(u.bodies.getFirst()).contains(image);

        String huge = body.replace(image, "A".repeat(RelayController.MAX_BODY));
        assertThat(post("/v1/chat/completions", huge, "Authorization", "Bearer " + KEY).statusCode()).isEqualTo(413);
    }

    @Test
    void badKeyRejected_unknownModelGets503() throws Exception {
        assertThat(post("/v1/chat/completions", "{\"model\":\"gpt-x\"}", "Authorization", "Bearer nope")
                .statusCode()).isEqualTo(401);
        HttpResponse<String> r = post("/v1/messages", "{\"model\":\"nobody\",\"messages\":[]}", "x-api-key", KEY);
        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(r.body()).contains("\"type\":\"error\"");
        assertThat(log(r)).containsEntry("status_code", 503);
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
        return jdbc.sql("select balance from users where id = :id").param("id", id).query(BigDecimal.class).single();
    }

    @Test
    void billing_chargesUsageWithCachePricesTimesGroupRatio() throws Exception {
        jdbc.sql("update users set group_ratio = 1.5").update();
        Upstream u = upstream();
        u.response = """
                data: {"type":"message_start","message":{"usage":{"input_tokens":5,"cache_creation_input_tokens":100,"cache_read_input_tokens":900,"output_tokens":1}}}

                data: {"type":"message_delta","delta":{},"usage":{"output_tokens":42}}

                """;
        channel("anthropic", u, "k", "{claude-x}", "{}", 0);

        HttpResponse<String> r = post("/v1/messages",
                "{\"model\":\"claude-x\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "x-api-key", KEY);

        // (5*3 + 42*15 + 900*0.3 + 100*3.75) per 1M tokens * 1.5 = 0.001935
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat((BigDecimal) log(r).get("cost")).isEqualByComparingTo("0.001935");
        assertThat(balance(userId)).isEqualByComparingTo("9.998065");
    }

    @Test
    void noBalance_rejectedWith402BeforeReachingUpstream() throws Exception {
        jdbc.sql("update users set balance = 0").update();
        Upstream u = upstream();
        channel("openai", u, "k", "{gpt-x}", "{}", 0);

        HttpResponse<String> r = post("/v1/chat/completions", "{\"model\":\"gpt-x\",\"messages\":[]}",
                "Authorization", "Bearer " + KEY);

        assertThat(r.statusCode()).isEqualTo(402);
        assertThat(r.body()).contains("insufficient_quota");
        assertThat(u.bodies).isEmpty();
        assertThat(log(r)).containsEntry("status_code", 402);
    }

    @Test
    void unpricedModel_rejectedBeforeReachingUpstream() throws Exception {
        Upstream u = upstream();
        channel("openai", u, "k", "{gpt-free}", "{}", 0);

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
                "{\"name\":\"c\",\"protocol\":\"gemini\",\"baseUrl\":\"http://x\",\"apiKey\":\"k\",\"models\":[\"m\"]}", ADMIN);
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(r.body()).contains("protocol must be openai or anthropic");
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
                 "models":["team/gpt"],"modelMap":{"team/gpt":"gpt-real"}}""".formatted(u.url())).body()).path("id").asLong();

        String channelList = admin("GET", "/admin/channels", null).body();
        assertThat(channelList).doesNotContain("upstream-secret").contains("gpt-real");
        assertThat(admin("GET", "/admin/users/" + newUser + "/keys", null).body())
                .contains(key.substring(0, 8)).doesNotContain(key);

        HttpResponse<String> r = post("/v1/chat/completions",
                "{\"model\":\"team/gpt\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", "Authorization", "Bearer " + key);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(u.headers.getFirst()).containsEntry("authorization", "Bearer upstream-secret");

        JsonNode logs = json.readTree(admin("GET", "/admin/logs?userId=" + newUser, null).body());
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).path("channel_id").asLong()).isEqualTo(ch);
        assertThat(logs.get(0).path("attempts").get(0).path("status").asInt()).isEqualTo(200);
        // 400*1 + 10*4 + 600*0.1 = 500 per 1M
        assertThat(logs.get(0).path("cost").decimalValue()).isEqualByComparingTo("0.0005");

        JsonNode stats = json.readTree(admin("GET", "/admin/stats?hours=1", null).body());
        assertThat(stats.get(0).path("cache_hit_rate").decimalValue()).isEqualByComparingTo("0.6");

        admin("DELETE", "/admin/keys/" + json.readTree(admin("GET", "/admin/users/" + newUser + "/keys", null).body())
                .get(0).path("id").asLong(), null);
        assertThat(post("/v1/chat/completions", "{\"model\":\"team/gpt\",\"messages\":[]}", "Authorization", "Bearer " + key)
                .statusCode()).isEqualTo(401);
    }
}
