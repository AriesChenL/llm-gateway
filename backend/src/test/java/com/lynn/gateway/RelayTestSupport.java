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

/** 转发集成测试的公共底座：真实 HTTP 入口 + PostgreSQL 容器 + 记录收到内容的假上游。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"gateway.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                "gateway.admin-token=" + RelayTestSupport.ADMIN,
                "gateway.billing.async-settle=false",
                "gateway.billing.account-cache-ttl=0ms",
                "gateway.upstream.stream-response-timeout=500ms",
                "gateway.upstream.non-stream-response-timeout=1s",
                "gateway.upstream.idle-timeout=500ms"})
@Import(RelayTestSupport.Containers.class)
abstract class RelayTestSupport {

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
                    "x-api-key", String.valueOf(ex.getRequestHeaders().getFirst("x-api-key")),
                    "typesafe-danger-zone-images", String.valueOf(ex.getRequestHeaders().getFirst("TypeSafe-Danger-Zone-Images"))));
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

    HttpResponse<String> chatWith(String key, String model) throws Exception {
        return post("/v1/chat/completions", "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}",
                "Authorization", "Bearer " + key);
    }
}
