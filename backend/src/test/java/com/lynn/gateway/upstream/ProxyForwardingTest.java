package com.lynn.gateway.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.protocol.GlmChatAdapter;
import com.lynn.gateway.protocol.OpenAiChatAdapter;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.upstream.sdk.AnthropicSdkExecutor;
import com.lynn.gateway.upstream.sdk.DeepSeekSdkExecutor;
import com.lynn.gateway.upstream.sdk.GeminiSdkExecutor;
import com.lynn.gateway.upstream.sdk.GlmSdkExecutor;
import com.lynn.gateway.upstream.sdk.OpenAiResponsesSdkExecutor;
import com.lynn.gateway.upstream.sdk.OpenAiSdkExecutor;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * 真实本地代理转发端到端单测（无外网/无 Docker 依赖）：
 * <ul>
 *   <li>本地 Mock HTTP Proxy（支持 407 Basic 鉴权校验）+ Mock Upstream</li>
 *   <li>本地 Mock SOCKS5 / SOCKS5h Proxy（完整 RFC 1928 + RFC 1929 用户名/密码鉴权 + 远程域名解析）</li>
 *   <li>验证 {@link UpstreamClient}（非流式、流式 SSE、GET /models、响应头超时）与全部 6 套官方 SDK 均实际通过代理转发</li>
 * </ul>
 */
class ProxyForwardingTest {

    private final UpstreamProperties props = new UpstreamProperties(
            Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(5));
    private final JsonMapper json = JsonMapper.builder().build();
    private final List<AutoCloseable> resources = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        for (AutoCloseable c : resources) {
            try {
                c.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
        resources.clear();
    }

    private <T extends AutoCloseable> T track(T c) {
        resources.add(c);
        return c;
    }

    @Test
    void upstreamClient_forwardsNonStreamStreamAndModelsThroughAuthenticatedHttpProxy() throws Exception {
        MockUpstream upstream = track(new MockUpstream());
        MockHttpProxy proxy = track(new MockHttpProxy("alice", "s3cr3t"));
        UpstreamClient client = new UpstreamClient(props);
        track(client::shutdown);

        Channel ch = new Channel(
                1, "oa-proxied", "openai", upstream.url(), "sk-live",
                proxy.urlWithAuth("alice", "s3cr3t"), Map.of(), 10, 1);
        OpenAiChatAdapter adapter = new OpenAiChatAdapter();

        // 1. 非流式转发
        upstream.responseBody = "{\"id\":\"cmpl-1\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"via-proxy\"}}]}";
        UpstreamResponse nonStream = client.send(ch, adapter, "gpt-4.1",
                "{\"model\":\"gpt-4.1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}".getBytes(StandardCharsets.UTF_8),
                false, null);
        try (InputStream in = nonStream.body()) {
            assertThat(nonStream.status()).isEqualTo(200);
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).contains("via-proxy");
        }
        assertThat(proxy.challengedCount.get()).isGreaterThanOrEqualTo(1);
        assertThat(proxy.authorizedPaths).contains("/v1/chat/completions");
        assertThat(upstream.receivedPaths).contains("/v1/chat/completions");

        // 2. 流式 SSE 转发
        upstream.contentType = "text/event-stream";
        upstream.responseBody = "data: {\"choices\":[{\"delta\":{\"content\":\"chunk-1\"}}]}\n\ndata: [DONE]\n\n";
        UpstreamResponse streamRes = client.send(ch, adapter, "gpt-4.1",
                "{\"model\":\"gpt-4.1\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}".getBytes(StandardCharsets.UTF_8),
                true, null);
        try (InputStream in = streamRes.body();
             BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            assertThat(streamRes.status()).isEqualTo(200);
            String all = br.lines().reduce("", (a, b) -> a + "\n" + b);
            assertThat(all).contains("chunk-1").contains("[DONE]");
        }
        assertThat(proxy.authorizedPaths).hasSizeGreaterThanOrEqualTo(2);

        // 3. GET /v1/models 拉取模型
        upstream.contentType = "application/json";
        upstream.responseBody = "{\"data\":[{\"id\":\"gpt-4.1\"},{\"id\":\"gpt-4o\"}]}";
        UpstreamResponse modelsRes = client.get(ch, adapter, "/v1/models");
        try (InputStream in = modelsRes.body()) {
            assertThat(modelsRes.status()).isEqualTo(200);
            List<String> ids = adapter.parseModelIds(json.readTree(in.readAllBytes()));
            assertThat(ids).containsExactly("gpt-4.1", "gpt-4o");
        }
        assertThat(proxy.authorizedPaths).contains("/v1/models");
    }

    @Test
    void upstreamClient_forwardsThroughAuthenticatedSocks5AndSocks5hRemoteDns() throws Exception {
        MockUpstream upstream = track(new MockUpstream());
        upstream.responseBody = "{\"data\":[{\"id\":\"socks-model\"}]}";
        MockSocks5Proxy socks = track(new MockSocks5Proxy("suser", "spass", upstream.port()));
        UpstreamClient client = new UpstreamClient(props);
        track(client::shutdown);
        OpenAiChatAdapter adapter = new OpenAiChatAdapter();

        // 1. socks5:// 带 RFC 1929 用户名/密码认证
        Channel socks5Ch = new Channel(
                2, "socks5-ch", "openai", upstream.url(), "sk-s5",
                "socks5://suser:spass@127.0.0.1:" + socks.port(), Map.of(), 10, 1);
        UpstreamResponse r1 = client.get(socks5Ch, adapter, "/v1/models");
        try (InputStream in = r1.body()) {
            assertThat(r1.status()).isEqualTo(200);
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).contains("socks-model");
        }
        assertThat(socks.authenticatedCount.get()).isGreaterThanOrEqualTo(1);

        // 2. socks5h:// 远程 DNS 解析：目标域名本地无法解析，完全交由 SOCKS5h 代理用 ATYP=0x03(DOMAIN) 解析并转发
        Channel socks5hCh = new Channel(
                3, "socks5h-ch", "openai", "http://remote-only.mock.invalid:" + upstream.port(), "sk-s5h",
                "socks5h://suser:spass@127.0.0.1:" + socks.port(), Map.of(), 10, 1);
        UpstreamResponse r2 = client.get(socks5hCh, adapter, "/v1/models");
        try (InputStream in = r2.body()) {
            assertThat(r2.status()).isEqualTo(200);
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).contains("socks-model");
        }
        assertThat(socks.observedDomainTargets).contains("remote-only.mock.invalid");
    }

    @Test
    void upstreamClient_throwsHttpTimeoutExceptionWhenHeadersStall() throws Exception {
        MockUpstream slow = track(new MockUpstream());
        slow.delayMs = 1500;
        slow.responseBody = "{\"choices\":[]}";
        UpstreamClient client = new UpstreamClient(new UpstreamProperties(
                Duration.ofSeconds(2), Duration.ofMillis(300), Duration.ofMillis(300), Duration.ofSeconds(2)));
        track(client::shutdown);

        Channel ch = new Channel(9, "slow", "openai", slow.url(), "sk-slow", null, Map.of(), 0, 1);
        assertThatThrownBy(() -> client.send(ch, new OpenAiChatAdapter(), "gpt-4.1",
                "{}".getBytes(StandardCharsets.UTF_8), false, null))
                .isInstanceOf(HttpTimeoutException.class);
    }

    @Test
    void allSixOfficialSdkExecutorsRouteThroughChannelProxy() throws Exception {
        MockUpstream upstream = track(new MockUpstream());
        MockHttpProxy httpProxy = track(new MockHttpProxy("sdkuser", "sdkpass"));
        MockSocks5Proxy socksProxy = track(new MockSocks5Proxy("suser", "spass", upstream.port()));
        String authHttpProxyUrl = httpProxy.urlWithAuth("sdkuser", "sdkpass");
        String authSocks5Url = "socks5://suser:spass@127.0.0.1:" + socksProxy.port();

        // 1. OpenAI Chat SDK
        OpenAiSdkExecutor oaExec = new OpenAiSdkExecutor(props);
        track(oaExec::close);
        upstream.responseBody = """
                {"id":"oa-p1","object":"chat.completion","created":1,"model":"gpt-4.1",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"oa-ok"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}""";
        Channel oaCh = new Channel(10, "oa", "openai", upstream.url(), "sk-oa", authHttpProxyUrl, Map.of(), 10, 1);
        CanonicalResponse oaRes = oaExec.complete(oaCh, sampleReq("gpt-4.1"), null);
        assertThat(oaRes.content()).containsExactly(new ContentPart.TextPart("oa-ok"));
        assertThat(httpProxy.authorizedPaths).contains("/v1/chat/completions");

        // 2. OpenAI Responses SDK
        OpenAiResponsesSdkExecutor respExec = new OpenAiResponsesSdkExecutor(props);
        track(respExec::close);
        upstream.responseBody = """
                {"id":"resp-p1","object":"response","created_at":1,"status":"completed","model":"gpt-4.1",
                 "output":[{"id":"m1","type":"message","role":"assistant","status":"completed",
                            "content":[{"type":"output_text","text":"resp-ok","annotations":[]}]}],
                 "usage":{"input_tokens":4,"output_tokens":2,"total_tokens":6}}""";
        Channel respCh = new Channel(11, "resp", "openai_responses", upstream.url(), "sk-r", authHttpProxyUrl, Map.of(), 10, 1);
        CanonicalResponse respRes = respExec.complete(respCh, sampleReq("gpt-4.1"), null);
        assertThat(respRes.content()).containsExactly(new ContentPart.TextPart("resp-ok"));
        assertThat(httpProxy.authorizedPaths).contains("/v1/responses");

        // 3. DeepSeek SDK
        DeepSeekSdkExecutor dsExec = new DeepSeekSdkExecutor(props);
        track(dsExec::close);
        upstream.responseBody = """
                {"id":"ds-p1","object":"chat.completion","created":1,"model":"deepseek-chat",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"ds-ok"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":3,"total_tokens":13}}""";
        Channel dsCh = new Channel(12, "ds", "deepseek", upstream.url(), "sk-ds", authHttpProxyUrl, Map.of(), 10, 1);
        CanonicalResponse dsRes = dsExec.complete(dsCh, sampleReq("deepseek-chat"), null);
        assertThat(dsRes.content()).containsExactly(new ContentPart.TextPart("ds-ok"));
        assertThat(httpProxy.authorizedPaths).contains("/chat/completions");

        // 4. Anthropic SDK (同时实测 HTTP 代理与 SOCKS5 代理)
        AnthropicSdkExecutor anExec = new AnthropicSdkExecutor(props);
        track(anExec::close);
        upstream.responseBody = """
                {"id":"msg-p1","type":"message","role":"assistant","model":"claude-sonnet-4",
                 "content":[{"type":"text","text":"claude-ok"}],"stop_reason":"end_turn","stop_sequence":null,
                 "usage":{"input_tokens":6,"output_tokens":2}}""";
        Channel anHttpCh = new Channel(13, "an-http", "anthropic", upstream.url(), "sk-ant", authHttpProxyUrl, Map.of(), 10, 1);
        assertThat(anExec.complete(anHttpCh, sampleReq("claude-sonnet-4"), null).content())
                .containsExactly(new ContentPart.TextPart("claude-ok"));
        assertThat(httpProxy.authorizedPaths).contains("/v1/messages");

        int socksBeforeAn = socksProxy.authenticatedCount.get();
        Channel anSocksCh = new Channel(14, "an-socks", "anthropic", upstream.url(), "sk-ant", authSocks5Url, Map.of(), 10, 1);
        assertThat(anExec.complete(anSocksCh, sampleReq("claude-sonnet-4"), null).content())
                .containsExactly(new ContentPart.TextPart("claude-ok"));
        assertThat(socksProxy.authenticatedCount.get()).isGreaterThan(socksBeforeAn);

        // 5. Gemini SDK (同时实测 HTTP 代理与 SOCKS5 代理)
        GeminiSdkExecutor gmExec = new GeminiSdkExecutor(props);
        track(gmExec::close);
        upstream.responseBody = """
                {"responseId":"gm-p1","candidates":[{"content":{"role":"model","parts":[{"text":"gemini-ok"}]},"finishReason":"STOP"}],
                 "usageMetadata":{"promptTokenCount":8,"candidatesTokenCount":3}}""";
        Channel gmHttpCh = new Channel(15, "gm-http", "gemini", upstream.url(), "AIza-k", authHttpProxyUrl, Map.of(), 10, 1);
        assertThat(gmExec.complete(gmHttpCh, sampleReq("gemini-2.5-pro"), null).content())
                .containsExactly(new ContentPart.TextPart("gemini-ok"));
        assertThat(httpProxy.authorizedPaths).contains("/v1beta/models/gemini-2.5-pro:generateContent");

        int socksBeforeGm = socksProxy.authenticatedCount.get();
        Channel gmSocksCh = new Channel(16, "gm-socks", "gemini", upstream.url(), "AIza-k", authSocks5Url, Map.of(), 10, 1);
        assertThat(gmExec.complete(gmSocksCh, sampleReq("gemini-2.5-pro"), null).content())
                .containsExactly(new ContentPart.TextPart("gemini-ok"));
        assertThat(socksProxy.authenticatedCount.get()).isGreaterThan(socksBeforeGm);

        // 6. GLM SDK (zai-sdk + UpstreamClient /models 均走代理)
        UpstreamClient upstreamClient = new UpstreamClient(props);
        track(upstreamClient::shutdown);
        GlmSdkExecutor glmExec = new GlmSdkExecutor(props, upstreamClient, new GlmChatAdapter(), json);
        track(glmExec::close);
        upstream.responseBody = """
                {"id":"glm-p1","created":1,"model":"glm-4.5",
                 "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"glm-ok"}}],
                 "usage":{"prompt_tokens":9,"completion_tokens":3,"total_tokens":12}}""";
        Channel glmCh = new Channel(17, "glm", "glm", upstream.url() + "/api/paas/v4", "zhipu-k", authHttpProxyUrl, Map.of(), 10, 1);
        assertThat(glmExec.complete(glmCh, sampleReq("glm-4.5"), null).content())
                .containsExactly(new ContentPart.TextPart("glm-ok"));
        assertThat(httpProxy.authorizedPaths).contains("/api/paas/v4/chat/completions");

        upstream.responseBody = "{\"data\":[{\"id\":\"glm-4.5\"}]}";
        assertThat(glmExec.listModels(glmCh)).containsExactly("glm-4.5");
        assertThat(httpProxy.authorizedPaths).contains("/api/paas/v4/models");
    }

    private static CanonicalRequest sampleReq(String model) {
        return new CanonicalRequest(
                model, false, List.of(),
                List.of(new CanonicalMessage(CanonicalMessage.Role.USER, List.of(new ContentPart.TextPart("ping")))),
                List.of(), null, null, null, 32, List.of(), Map.of());
    }

    // ---------- 本地轻量 Mock Upstream ----------

    private static final class MockUpstream implements AutoCloseable {
        final HttpServer server;
        final List<String> receivedPaths = new CopyOnWriteArrayList<>();
        volatile String contentType = "application/json";
        volatile String responseBody = "{}";
        volatile long delayMs = 0;

        MockUpstream() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        private void handle(HttpExchange ex) throws IOException {
            ex.getRequestBody().readAllBytes();
            receivedPaths.add(ex.getRequestURI().getPath());
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] out = responseBody.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", contentType);
            ex.sendResponseHeaders(200, out.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        }

        int port() { return server.getAddress().getPort(); }
        String url() { return "http://127.0.0.1:" + port(); }

        @Override
        public void close() { server.stop(0); }
    }

    // ---------- 本地轻量 Mock HTTP Forward Proxy（带 RFC 7235 407 Basic 代理鉴权） ----------

    private static final class MockHttpProxy implements AutoCloseable {
        final HttpServer server;
        final OkHttpClient forwarder = new OkHttpClient();
        final String expectedAuthHeader;
        final AtomicInteger challengedCount = new AtomicInteger();
        final List<String> authorizedPaths = new CopyOnWriteArrayList<>();

        MockHttpProxy(String user, String pass) throws IOException {
            this.expectedAuthHeader = "Basic " + Base64.getEncoder()
                    .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext("/", this::handle);
            this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            this.server.start();
        }

        private void handle(HttpExchange ex) throws IOException {
            byte[] reqBytes = ex.getRequestBody().readAllBytes();
            String proxyAuth = ex.getRequestHeaders().getFirst("Proxy-Authorization");
            if (!expectedAuthHeader.equals(proxyAuth)) {
                challengedCount.incrementAndGet();
                ex.getResponseHeaders().set("Proxy-Authenticate", "Basic realm=\"mock-proxy\"");
                ex.sendResponseHeaders(407, -1);
                ex.close();
                return;
            }

            URI target = ex.getRequestURI();
            authorizedPaths.add(target.getPath());
            Request.Builder fb = new Request.Builder().url(target.toString());
            ex.getRequestHeaders().forEach((k, vals) -> {
                if (!k.equalsIgnoreCase("Proxy-Authorization")
                        && !k.equalsIgnoreCase("Host")
                        && !k.equalsIgnoreCase("Content-Length")
                        && !k.equalsIgnoreCase("Transfer-Encoding")) {
                    for (String v : vals) fb.addHeader(k, v);
                }
            });
            String method = ex.getRequestMethod();
            if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
                fb.method(method, null);
            } else {
                String ct = ex.getRequestHeaders().getFirst("Content-Type");
                okhttp3.MediaType mt = ct != null ? okhttp3.MediaType.parse(ct) : null;
                fb.method(method, okhttp3.RequestBody.create(reqBytes, mt));
            }

            try (Response upstreamRes = forwarder.newCall(fb.build()).execute()) {
                byte[] resBytes = upstreamRes.body() != null ? upstreamRes.body().bytes() : new byte[0];
                String resCt = upstreamRes.header("Content-Type");
                if (resCt != null) ex.getResponseHeaders().set("Content-Type", resCt);
                ex.sendResponseHeaders(upstreamRes.code(), resBytes.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(resBytes);
                }
            }
        }

        String urlWithAuth(String user, String pass) {
            return "http://" + user + ":" + pass + "@127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
            ProxySupport.closeQuietly(forwarder);
        }
    }

    // ---------- 本地轻量 Mock SOCKS5 / SOCKS5h Proxy（RFC 1928 + RFC 1929 认证 + 远程域名重写） ----------

    private static final class MockSocks5Proxy implements AutoCloseable {
        final ServerSocket listener;
        final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        final String expectedUser;
        final String expectedPass;
        final int overrideTargetPort;
        final AtomicInteger authenticatedCount = new AtomicInteger();
        final List<String> observedDomainTargets = new CopyOnWriteArrayList<>();
        volatile boolean running = true;

        MockSocks5Proxy(String user, String pass, int overrideTargetPort) throws IOException {
            this.expectedUser = user;
            this.expectedPass = pass;
            this.overrideTargetPort = overrideTargetPort;
            this.listener = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            pool.execute(this::acceptLoop);
        }

        int port() { return listener.getLocalPort(); }

        private void acceptLoop() {
            while (running) {
                try {
                    Socket client = listener.accept();
                    pool.execute(() -> handleClient(client));
                } catch (IOException e) {
                    if (!running) return;
                }
            }
        }

        private void handleClient(Socket client) {
            try (client) {
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();

                // 1. Greeting
                byte[] greeting = readExact(in, 2);
                if (greeting[0] != 0x05) return;
                int nMethods = greeting[1] & 0xFF;
                byte[] methods = readExact(in, nMethods);
                boolean supportsUserPass = false;
                for (byte m : methods) {
                    if (m == 0x02) {
                        supportsUserPass = true;
                        break;
                    }
                }
                if (!supportsUserPass) {
                    out.write(new byte[] {0x05, (byte) 0xFF});
                    out.flush();
                    return;
                }
                out.write(new byte[] {0x05, 0x02});
                out.flush();

                // 2. RFC 1929 User/Pass subnegotiation
                byte[] authHead = readExact(in, 2);
                int ulen = authHead[1] & 0xFF;
                String user = new String(readExact(in, ulen), StandardCharsets.UTF_8);
                int plen = readExact(in, 1)[0] & 0xFF;
                String pass = new String(readExact(in, plen), StandardCharsets.UTF_8);
                if (!expectedUser.equals(user) || !expectedPass.equals(pass)) {
                    out.write(new byte[] {0x01, 0x01});
                    out.flush();
                    return;
                }
                authenticatedCount.incrementAndGet();
                out.write(new byte[] {0x01, 0x00});
                out.flush();

                // 3. CONNECT request
                byte[] reqHead = readExact(in, 4);
                byte atyp = reqHead[3];
                String targetHost;
                if (atyp == 0x01) {
                    targetHost = InetAddress.getByAddress(readExact(in, 4)).getHostAddress();
                } else if (atyp == 0x03) {
                    int len = readExact(in, 1)[0] & 0xFF;
                    targetHost = new String(readExact(in, len), StandardCharsets.UTF_8);
                    observedDomainTargets.add(targetHost);
                } else if (atyp == 0x04) {
                    targetHost = InetAddress.getByAddress(readExact(in, 16)).getHostAddress();
                } else {
                    return;
                }
                byte[] portBytes = readExact(in, 2);
                int targetPort = ((portBytes[0] & 0xFF) << 8) | (portBytes[1] & 0xFF);

                // 模拟远程解析：若目标为测试虚拟域名，解析到 127.0.0.1:overrideTargetPort
                String connectHost = targetHost.endsWith(".invalid") ? "127.0.0.1" : targetHost;
                int connectPort = targetHost.endsWith(".invalid") ? overrideTargetPort : targetPort;

                try (Socket remote = new Socket(connectHost, connectPort)) {
                    out.write(new byte[] {0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0});
                    out.flush();
                    InputStream remoteIn = remote.getInputStream();
                    OutputStream remoteOut = remote.getOutputStream();
                    var f = pool.submit(() -> copyQuietly(remoteIn, out));
                    copyQuietly(in, remoteOut);
                    remote.shutdownOutput();
                    try { f.get(); } catch (Exception ignored) {}
                }
            } catch (IOException ignored) {
                // connection closed
            }
        }

        private static byte[] readExact(InputStream in, int len) throws IOException {
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(buf, off, len - off);
                if (n < 0) throw new EOFException();
                off += n;
            }
            return buf;
        }

        private static void copyQuietly(InputStream in, OutputStream out) {
            try {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            } catch (IOException ignored) {
                // pipe closed
            }
        }

        @Override
        public void close() throws IOException {
            running = false;
            listener.close();
            pool.shutdownNow();
        }
    }
}
