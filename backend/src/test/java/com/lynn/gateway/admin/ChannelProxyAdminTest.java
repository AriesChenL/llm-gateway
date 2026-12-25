package com.lynn.gateway.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lynn.gateway.admin.dto.ChannelRequest;
import com.lynn.gateway.admin.dto.UpstreamModels;
import com.lynn.gateway.admin.dto.UpstreamModelsRequest;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.ChannelSummary;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.protocol.AnthropicMessagesAdapter;
import com.lynn.gateway.protocol.DeepSeekChatAdapter;
import com.lynn.gateway.protocol.GeminiGenerateContentAdapter;
import com.lynn.gateway.protocol.GlmChatAdapter;
import com.lynn.gateway.protocol.OpenAiChatAdapter;
import com.lynn.gateway.protocol.OpenAiResponsesAdapter;
import com.lynn.gateway.protocol.ProtocolRegistry;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelRepository;
import com.lynn.gateway.upstream.ProxySupport;
import com.lynn.gateway.upstream.UpstreamClient;
import com.lynn.gateway.upstream.UpstreamProperties;
import com.lynn.gateway.upstream.sdk.AnthropicSdkExecutor;
import com.lynn.gateway.upstream.sdk.DeepSeekSdkExecutor;
import com.lynn.gateway.upstream.sdk.GeminiSdkExecutor;
import com.lynn.gateway.upstream.sdk.GlmSdkExecutor;
import com.lynn.gateway.upstream.sdk.OpenAiResponsesSdkExecutor;
import com.lynn.gateway.upstream.sdk.OpenAiSdkExecutor;
import com.lynn.gateway.upstream.sdk.VendorSdkRegistry;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.json.JsonMapper;

/**
 * 渠道代理 CRUD（脱敏/保留密码/更新/清空/非法拒绝）与全部 6 协议通过代理实时拉取上游模型的回归测试。
 */
class ChannelProxyAdminTest {

    private final List<AutoCloseable> resources = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        for (AutoCloseable c : resources) {
            try { c.close(); } catch (Exception ignored) {}
        }
        resources.clear();
    }

    private <T extends AutoCloseable> T track(T c) {
        resources.add(c);
        return c;
    }

    @Test
    void channelCrudMasksPreservesReplacesClearsAndRejectsInvalidProxyUrl() {
        Map<Long, ChannelEntity> store = new ConcurrentHashMap<>();
        AtomicLong seq = new AtomicLong(1);

        ChannelRepository channelRepo = mock(ChannelRepository.class);
        when(channelRepo.save(any(ChannelEntity.class))).thenAnswer(inv -> {
            ChannelEntity e = inv.getArgument(0);
            if (e.getId() == null) setId(e, seq.getAndIncrement());
            store.put(e.getId(), e);
            return e;
        });
        when(channelRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(store.get(inv.<Long>getArgument(0))));
        when(channelRepo.findAllByOrderByPriorityDescIdAsc()).thenAnswer(_ -> List.copyOf(store.values()));

        ModelRepository modelRepo = mock(ModelRepository.class);
        when(modelRepo.existsById("gpt-4.1")).thenReturn(true);

        ChannelHealth health = mock(ChannelHealth.class);
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        ProtocolRegistry protocols = new ProtocolRegistry(List.of(new OpenAiChatAdapter()));
        ChannelAdminService service = new ChannelAdminService(channelRepo, modelRepo, health, events, protocols);

        // 1. 创建带密码代理的渠道
        long id = service.create(new ChannelRequest(
                "oa-proxy", "openai", "https://api.openai.com", "sk-secret",
                "http://alice:my-secret-pw@proxy.example.com:8080",
                List.of(new ChannelRequest.Deployment("gpt-4.1", null)), 10, 1, true));

        ChannelEntity saved = store.get(id);
        assertThat(saved.getProxyUrl()).isEqualTo("http://alice:my-secret-pw@proxy.example.com:8080");
        ChannelSummary summary = service.list().getFirst();
        assertThat(summary.proxyUrl()).isEqualTo("http://alice:****@proxy.example.com:8080");

        // 2. 编辑时回传脱敏代理 → 保留原密码不丢失
        service.update(id, new ChannelRequest(
                "oa-proxy-renamed", "openai", "https://api.openai.com", null,
                "http://alice:****@proxy.example.com:8080",
                List.of(new ChannelRequest.Deployment("gpt-4.1", null)), 20, 2, true));
        assertThat(store.get(id).getProxyUrl()).isEqualTo("http://alice:my-secret-pw@proxy.example.com:8080");
        assertThat(store.get(id).toSummary().proxyUrl()).isEqualTo("http://alice:****@proxy.example.com:8080");

        // 3. 编辑时更新为无密码 SOCKS5 代理 → 明文原样返回
        service.update(id, new ChannelRequest(
                "oa-proxy-renamed", "openai", "https://api.openai.com", null,
                "socks5://127.0.0.1:1080",
                List.of(new ChannelRequest.Deployment("gpt-4.1", null)), 20, 2, true));
        assertThat(store.get(id).getProxyUrl()).isEqualTo("socks5://127.0.0.1:1080");
        assertThat(store.get(id).toSummary().proxyUrl()).isEqualTo("socks5://127.0.0.1:1080");

        // 4. 编辑时传空串 → 清空为直连 null
        service.update(id, new ChannelRequest(
                "oa-proxy-renamed", "openai", "https://api.openai.com", null,
                "",
                List.of(new ChannelRequest.Deployment("gpt-4.1", null)), 20, 2, true));
        assertThat(store.get(id).getProxyUrl()).isNull();
        assertThat(store.get(id).toSummary().proxyUrl()).isNull();

        // 5. 非法代理格式返回 400
        assertThatThrownBy(() -> service.create(new ChannelRequest(
                "bad-proxy", "openai", "https://api.openai.com", "sk-secret",
                "ftp://127.0.0.1:21",
                List.of(new ChannelRequest.Deployment("gpt-4.1", null)), 10, 1, true)))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).status()).isEqualTo(400));
    }

    @Test
    void upstreamModelsFetchesAcrossAllSixProtocolsUsingInlineAndSavedProxies() throws Exception {
        UpstreamProperties props = new UpstreamProperties(
                Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(5));
        JsonMapper json = JsonMapper.builder().build();
        UpstreamClient upstreamClient = new UpstreamClient(props);
        track(upstreamClient::shutdown);

        GlmChatAdapter glmAdapter = new GlmChatAdapter();
        ProtocolRegistry protocols = new ProtocolRegistry(List.of(
                new OpenAiChatAdapter(), new OpenAiResponsesAdapter(), new AnthropicMessagesAdapter(),
                new GeminiGenerateContentAdapter(), new DeepSeekChatAdapter(), glmAdapter));
        OpenAiSdkExecutor oaExec = new OpenAiSdkExecutor(props);
        OpenAiResponsesSdkExecutor respExec = new OpenAiResponsesSdkExecutor(props);
        AnthropicSdkExecutor anExec = new AnthropicSdkExecutor(props);
        GeminiSdkExecutor gmExec = new GeminiSdkExecutor(props);
        DeepSeekSdkExecutor dsExec = new DeepSeekSdkExecutor(props);
        GlmSdkExecutor glmExec = new GlmSdkExecutor(props, upstreamClient, glmAdapter, json);
        track(oaExec::close);
        track(respExec::close);
        track(anExec::close);
        track(gmExec::close);
        track(dsExec::close);
        track(glmExec::close);
        VendorSdkRegistry sdkRegistry = new VendorSdkRegistry(List.of(oaExec, respExec, anExec, gmExec, dsExec, glmExec));

        MockUpstream upstream = track(new MockUpstream());
        MockAuthProxy proxy = track(new MockAuthProxy("puser", "ppass"));
        String authProxy = proxy.urlWithAuth();

        ChannelEntity savedChannel = new ChannelEntity("sk-saved-openai");
        setId(savedChannel, 42L);
        savedChannel.configure("saved-oa", "openai", upstream.url(), authProxy, Map.of("gpt-4.1", "gpt-4.1"), 10, 1, true);

        ChannelRepository channelRepo = mock(ChannelRepository.class);
        when(channelRepo.findById(42L)).thenReturn(Optional.of(savedChannel));

        ChannelTester tester = new ChannelTester(channelRepo, upstreamClient, json, protocols,
                new com.lynn.gateway.protocol.embedding.EmbeddingRegistry(List.of()), sdkRegistry,
                com.lynn.gateway.audit.AdminAuditService.NOOP);

        // 1. 新建态 openai + 临时代理
        upstream.status = 200;
        upstream.body = "{\"data\":[{\"id\":\"gpt-4o\"},{\"id\":\"gpt-4.1\"},{\"id\":\"gpt-4.1\"}]}";
        UpstreamModels oaModels = tester.upstreamModels(
                new UpstreamModelsRequest("openai", upstream.url(), "sk-new", authProxy, null));
        assertThat(oaModels.models()).containsExactly("gpt-4.1", "gpt-4o");
        assertThat(proxy.paths).contains("/v1/models");

        // 2. 新建态 openai_responses + 临时代理
        UpstreamModels respModels = tester.upstreamModels(
                new UpstreamModelsRequest("openai_responses", upstream.url() + "/v1", "sk-new", authProxy, null));
        assertThat(respModels.models()).containsExactly("gpt-4.1", "gpt-4o");

        // 3. 新建态 anthropic + 临时代理（校验 x-api-key + anthropic-version）
        upstream.body = "{\"data\":[{\"id\":\"claude-sonnet-4-20250514\"}]}";
        UpstreamModels anModels = tester.upstreamModels(
                new UpstreamModelsRequest("anthropic", upstream.url(), "sk-ant", authProxy, null));
        assertThat(anModels.models()).containsExactly("claude-sonnet-4-20250514");
        assertThat(upstream.lastHeaders.get("x-api-key")).isEqualTo("sk-ant");
        assertThat(upstream.lastHeaders.get("anthropic-version")).isNotBlank();

        // 4. 新建态 gemini + 临时代理（剥离 models/，保留 generateContent 与 embedContent，过滤其他方法）
        upstream.body = """
                {"models":[
                  {"name":"models/gemini-2.5-pro","supportedGenerationMethods":["generateContent"]},
                  {"name":"models/text-embedding-004","supportedGenerationMethods":["embedContent"]},
                  {"name":"models/aqa","supportedGenerationMethods":["generateAnswer"]}
                ]}""";
        UpstreamModels gmModels = tester.upstreamModels(
                new UpstreamModelsRequest("gemini", upstream.url(), "AIza-k", authProxy, null));
        assertThat(gmModels.models()).containsExactly("gemini-2.5-pro", "text-embedding-004");
        assertThat(proxy.paths).contains("/v1beta/models");

        // 5. 新建态 deepseek + 临时代理
        upstream.body = "{\"object\":\"list\",\"data\":[{\"id\":\"deepseek-reasoner\",\"object\":\"model\",\"created\":1,\"owned_by\":\"deepseek\"},{\"id\":\"deepseek-chat\",\"object\":\"model\",\"created\":1,\"owned_by\":\"deepseek\"}]}";
        UpstreamModels dsModels = tester.upstreamModels(
                new UpstreamModelsRequest("deepseek", upstream.url(), "sk-ds", authProxy, null));
        assertThat(dsModels.models()).containsExactly("deepseek-chat", "deepseek-reasoner");
        assertThat(proxy.paths).contains("/models");

        // 6. 新建态 glm 正常返回与 404 友好提示
        upstream.body = "{\"data\":[{\"id\":\"glm-4.5\"}]}";
        UpstreamModels glmOk = tester.upstreamModels(
                new UpstreamModelsRequest("glm", upstream.url() + "/api/paas/v4", "z-key", authProxy, null));
        assertThat(glmOk.models()).containsExactly("glm-4.5");
        assertThat(proxy.paths).contains("/api/paas/v4/models");

        upstream.status = 404;
        upstream.body = "{\"error\":{\"code\":\"404\",\"message\":\"Not Found\"}}";
        assertThatThrownBy(() -> tester.upstreamModels(
                new UpstreamModelsRequest("glm", upstream.url() + "/api/paas/v4", "z-key", authProxy, null)))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("BigModel v4")
                .hasMessageContaining("手动填写");

        // 7. 编辑态回传脱敏代理 + 空 apiKey → 自动回退已保存密钥与已解密代理
        upstream.status = 200;
        upstream.body = "{\"data\":[{\"id\":\"gpt-4.1\"}]}";
        int proxyHitsBefore = proxy.paths.size();
        UpstreamModels editMasked = tester.upstreamModels(new UpstreamModelsRequest(
                "openai", upstream.url(), null, "http://puser:****@127.0.0.1:" + proxy.port(), 42L));
        assertThat(editMasked.models()).containsExactly("gpt-4.1");
        assertThat(proxy.paths.size()).isGreaterThan(proxyHitsBefore);
        assertThat(upstream.lastHeaders.get("Authorization")).isEqualTo("Bearer sk-saved-openai");

        // 8. 编辑态主动清空 proxyUrl 为 "" → 改走直连不经过代理
        int proxyHitsBeforeDirect = proxy.paths.size();
        UpstreamModels editCleared = tester.upstreamModels(
                new UpstreamModelsRequest("openai", upstream.url(), null, "", 42L));
        assertThat(editCleared.models()).containsExactly("gpt-4.1");
        assertThat(proxy.paths.size()).isEqualTo(proxyHitsBeforeDirect);
    }

    private static void setId(ChannelEntity entity, long id) {
        try {
            Field f = ChannelEntity.class.getDeclaredField("id");
            f.setAccessible(true);
            f.set(entity, id);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class MockUpstream implements AutoCloseable {
        final HttpServer server;
        volatile int status = 200;
        volatile String body = "{}";
        volatile Map<String, String> lastHeaders = Map.of();

        MockUpstream() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        private void handle(HttpExchange ex) throws IOException {
            ex.getRequestBody().readAllBytes();
            Map<String, String> hdrs = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            ex.getRequestHeaders().forEach((k, v) -> {
                if (v != null && !v.isEmpty()) hdrs.put(k, v.getFirst());
            });
            lastHeaders = hdrs;
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        }

        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        @Override
        public void close() { server.stop(0); }
    }

    private static final class MockAuthProxy implements AutoCloseable {
        final HttpServer server;
        final OkHttpClient forwarder = new OkHttpClient();
        final String user;
        final String pass;
        final String expectedAuth;
        final List<String> paths = new CopyOnWriteArrayList<>();

        MockAuthProxy(String user, String pass) throws IOException {
            this.user = user;
            this.pass = pass;
            this.expectedAuth = "Basic " + Base64.getEncoder()
                    .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext("/", this::handle);
            this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            this.server.start();
        }

        private void handle(HttpExchange ex) throws IOException {
            ex.getRequestBody().readAllBytes();
            if (!expectedAuth.equals(ex.getRequestHeaders().getFirst("Proxy-Authorization"))) {
                ex.getResponseHeaders().set("Proxy-Authenticate", "Basic realm=\"test\"");
                ex.sendResponseHeaders(407, -1);
                ex.close();
                return;
            }
            URI target = ex.getRequestURI();
            paths.add(target.getPath());
            Request.Builder fb = new Request.Builder().url(target.toString()).get();
            ex.getRequestHeaders().forEach((k, vals) -> {
                if (!k.equalsIgnoreCase("Proxy-Authorization") && !k.equalsIgnoreCase("Host")) {
                    for (String v : vals) fb.addHeader(k, v);
                }
            });
            try (Response res = forwarder.newCall(fb.build()).execute()) {
                byte[] bytes = res.body() != null ? res.body().bytes() : new byte[0];
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(res.code(), bytes.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(bytes);
                }
            }
        }

        int port() { return server.getAddress().getPort(); }
        String urlWithAuth() { return "http://" + user + ":" + pass + "@127.0.0.1:" + port(); }

        @Override
        public void close() {
            server.stop(0);
            ProxySupport.closeQuietly(forwarder);
        }
    }
}
