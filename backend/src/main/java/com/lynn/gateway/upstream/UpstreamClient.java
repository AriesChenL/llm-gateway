package com.lynn.gateway.upstream;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalListener;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.protocol.ProtocolAdapter;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 向一个渠道发送一次请求（基于 OkHttp 4.12，支持直连以及渠道独立的 HTTP / HTTPS / SOCKS5 / SOCKS5h 转发代理与认证）。
 * 连接、等响应头、读响应体三个阶段各有超时（见 {@link UpstreamProperties}），
 * 前两个超时抛 {@link java.net.http.HttpTimeoutException}，读响应体超时抛 {@link IdleTimeoutException}。
 */
@Component
@EnableConfigurationProperties(UpstreamProperties.class)
public class UpstreamClient {
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");

    private final UpstreamProperties properties;
    /** 所有直连与代理 OkHttpClient 共用的轻量虚拟线程调度器（各代理仍拥有独立连接池防止跨代理复用）。 */
    private final ExecutorService dispatcherExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Dispatcher sharedDispatcher = createDispatcher(dispatcherExecutor);
    private final OkHttpClient directClient;
    private final OkHttpClient directStreamClient;
    private final Duration streamSocketReadTimeout;
    private final Cache<ProxyConfig, OkHttpClient> proxyClients;
    /** 所有响应流共用的空闲检查与响应头超时守卫线程，任务很轻。 */
    private final ScheduledExecutorService watchdogs = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("upstream-idle-watchdog").factory());

    public UpstreamClient(UpstreamProperties properties) {
        this.properties = properties;
        this.streamSocketReadTimeout = maxDuration(properties.streamResponseTimeout(), properties.idleTimeout().plusSeconds(5));
        this.directClient = new OkHttpClient.Builder()
                .dispatcher(sharedDispatcher)
                .connectionPool(new ConnectionPool(256, 5, TimeUnit.MINUTES))
                .retryOnConnectionFailure(false)
                .connectTimeout(properties.connectTimeout())
                .readTimeout(properties.nonStreamResponseTimeout())
                .writeTimeout(Duration.ofSeconds(30))
                .callTimeout(Duration.ZERO)
                .build();
        this.directStreamClient = this.directClient.newBuilder()
                .readTimeout(this.streamSocketReadTimeout)
                .build();
        this.proxyClients = Caffeine.newBuilder()
                .maximumSize(64)
                .expireAfterAccess(Duration.ofMinutes(10))
                .removalListener((RemovalListener<ProxyConfig, OkHttpClient>) (_, v, _) -> {
                    if (v != null) {
                        v.connectionPool().evictAll();
                    }
                })
                .build();
    }

    /**
     * 拼接渠道基础地址与协议路径，委托给 {@link UpstreamUrls#resolveUri(String, String)}。
     */
    public static URI resolveUri(String baseUrl, String path) {
        return UpstreamUrls.resolveUri(baseUrl, path);
    }

    public UpstreamResponse send(Channel channel, ProtocolAdapter protocol, String upstreamModel,
                                 byte[] body, boolean stream, HttpServletRequest client)
            throws IOException, InterruptedException {
        return sendPath(channel, protocol, protocol.upstreamPath(upstreamModel, stream), body, stream, client);
    }

    /** 向渠道指定相对路径发送 JSON POST 请求（复用于对话转发与 Embeddings 等非对话端点）。 */
    public UpstreamResponse sendPath(Channel channel, ProtocolAdapter protocol, String relativePath,
                                     byte[] body, boolean stream, HttpServletRequest client)
            throws IOException, InterruptedException {
        URI uri = resolveUri(channel.baseUrl(), relativePath);
        Request.Builder reqBuilder = new Request.Builder()
                .url(uri.toString())
                .header("Content-Type", "application/json")
                .post(RequestBody.create(body, JSON_MEDIA_TYPE));
        applyProtocolHeaders(reqBuilder, uri, protocol, channel.apiKey(), client);

        Duration headerTimeout = stream ? properties.streamResponseTimeout() : properties.nonStreamResponseTimeout();
        // 流式场景由 IdleTimeoutInputStream 负责帧间空闲超时；给底层 socket 留足冗余避免早于 idleTimeout 触发
        Duration socketReadTimeout = stream
                ? maxDuration(headerTimeout, properties.idleTimeout().plusSeconds(5))
                : headerTimeout;

        ExecutedCall executed = execute(channel, reqBuilder.build(), headerTimeout, socketReadTimeout);
        Response res = executed.response();
        ResponseBody resBody = res.body();
        if (resBody == null) {
            res.close();
            return new UpstreamResponse(res.code(), toHttpHeaders(res.headers().toMultimap()), InputStream.nullInputStream());
        }
        return new UpstreamResponse(res.code(), toHttpHeaders(res.headers().toMultimap()),
                new IdleTimeoutInputStream(resBody.byteStream(), properties.idleTimeout(), watchdogs, executed.call()::cancel));
    }

    /** 不带请求体的 GET，比如拉取上游模型列表；响应体一次读完，不需要空闲超时。 */
    public UpstreamResponse get(Channel channel, ProtocolAdapter protocol, String path)
            throws IOException, InterruptedException {
        URI uri = resolveUri(channel.baseUrl(), path);
        Request.Builder reqBuilder = new Request.Builder()
                .url(uri.toString())
                .get();
        applyProtocolHeaders(reqBuilder, uri, protocol, channel.apiKey(), null);

        Duration timeout = properties.streamResponseTimeout();
        Response res = execute(channel, reqBuilder.build(), timeout, timeout).response();
        ResponseBody resBody = res.body();
        if (resBody == null) {
            res.close();
            return new UpstreamResponse(res.code(), toHttpHeaders(res.headers().toMultimap()), InputStream.nullInputStream());
        }
        return new UpstreamResponse(res.code(), toHttpHeaders(res.headers().toMultimap()), resBody.byteStream());
    }

    private record ExecutedCall(Call call, Response response) {}

    private ExecutedCall execute(Channel channel, Request request, Duration headerTimeout, Duration socketReadTimeout)
            throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("interrupted before upstream request");
        }
        OkHttpClient client = clientFor(channel, socketReadTimeout);
        Call call = client.newCall(request);
        AtomicBoolean timedOut = new AtomicBoolean(false);
        long timeoutMs = Math.max(1L, headerTimeout.toMillis());
        ScheduledFuture<?> guard = watchdogs.schedule(() -> {
            timedOut.set(true);
            call.cancel();
        }, timeoutMs, TimeUnit.MILLISECONDS);

        try {
            Response response = call.execute();
            guard.cancel(false);
            return new ExecutedCall(call, response);
        } catch (IOException e) {
            guard.cancel(false);
            if (Thread.currentThread().isInterrupted() && !timedOut.get()) {
                InterruptedException ie = new InterruptedException("interrupted during upstream request");
                ie.initCause(e);
                throw ie;
            }
            if (timedOut.get() || isTimeout(e)) {
                java.net.http.HttpTimeoutException hte = new java.net.http.HttpTimeoutException(
                        e.getMessage() != null ? e.getMessage() : "upstream request timed out");
                hte.initCause(e);
                throw hte;
            }
            throw e;
        }
    }

    private OkHttpClient clientFor(Channel channel, Duration socketReadTimeout) {
        ProxyConfig proxy = ProxyConfig.parse(channel.proxyUrl());
        if (proxy == null) {
            if (socketReadTimeout.equals(properties.nonStreamResponseTimeout())) return directClient;
            if (socketReadTimeout.equals(streamSocketReadTimeout)) return directStreamClient;
            return directClient.newBuilder().readTimeout(socketReadTimeout).build();
        }
        OkHttpClient base = proxyClients.get(proxy, this::buildProxyClient);
        if (socketReadTimeout.equals(properties.nonStreamResponseTimeout())) return base;
        return base.newBuilder()
                .readTimeout(socketReadTimeout)
                .build();
    }

    private OkHttpClient buildProxyClient(ProxyConfig proxy) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .dispatcher(sharedDispatcher)
                .connectionPool(new ConnectionPool(64, 5, TimeUnit.MINUTES))
                .retryOnConnectionFailure(false)
                .connectTimeout(properties.connectTimeout())
                .readTimeout(properties.nonStreamResponseTimeout())
                .writeTimeout(Duration.ofSeconds(30))
                .callTimeout(Duration.ZERO);
        ProxySupport.applyProxy(builder, proxy);
        return builder.build();
    }

    private static void applyProtocolHeaders(Request.Builder reqBuilder, URI uri, ProtocolAdapter protocol,
                                             String apiKey, HttpServletRequest client) {
        HttpRequest.Builder collector = HttpRequest.newBuilder(uri);
        protocol.applyUpstreamHeaders(collector, apiKey, client);
        for (Map.Entry<String, List<String>> entry : collector.build().headers().map().entrySet()) {
            for (String value : entry.getValue()) {
                reqBuilder.addHeader(entry.getKey(), value);
            }
        }
    }

    private static HttpHeaders toHttpHeaders(Map<String, List<String>> multimap) {
        return HttpHeaders.of(multimap, (_, _) -> true);
    }

    private static boolean isTimeout(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof SocketTimeoutException) return true;
            if (cur instanceof InterruptedIOException iio
                    && iio.getMessage() != null
                    && iio.getMessage().toLowerCase().contains("timeout")) {
                return true;
            }
        }
        return false;
    }

    private static Duration maxDuration(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static Dispatcher createDispatcher(ExecutorService executor) {
        Dispatcher d = new Dispatcher(executor);
        d.setMaxRequests(1024);
        d.setMaxRequestsPerHost(256);
        return d;
    }

    @PreDestroy
    public void shutdown() {
        watchdogs.shutdownNow();
        proxyClients.invalidateAll();
        proxyClients.cleanUp();
        directClient.connectionPool().evictAll();
        dispatcherExecutor.shutdown();
    }
}
