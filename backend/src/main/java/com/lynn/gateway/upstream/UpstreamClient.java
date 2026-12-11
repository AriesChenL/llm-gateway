package com.lynn.gateway.upstream;

import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.protocol.ProtocolAdapter;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 向一个渠道发送一次请求。连接、等响应头、读响应体三个阶段各有超时（见 {@link UpstreamProperties}），
 * 前两个超时抛 {@link java.net.http.HttpTimeoutException}，读响应体超时抛 {@link IdleTimeoutException}。
 */
@Component
@EnableConfigurationProperties(UpstreamProperties.class)
public class UpstreamClient {
    private final UpstreamProperties properties;
    private final HttpClient http;
    /** 所有响应流共用的空闲检查线程，任务很轻。 */
    private final ScheduledExecutorService watchdogs = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("upstream-idle-watchdog").factory());

    public UpstreamClient(UpstreamProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public UpstreamResponse send(Channel channel, ProtocolAdapter protocol, byte[] body, boolean stream,
                                 HttpServletRequest client) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(channel.baseUrl() + protocol.path()))
                .timeout(stream ? properties.streamResponseTimeout() : properties.nonStreamResponseTimeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        protocol.applyUpstreamHeaders(b, channel.apiKey(), client);
        HttpResponse<InputStream> res = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        return new UpstreamResponse(res.statusCode(), res.headers(),
                new IdleTimeoutInputStream(res.body(), properties.idleTimeout(), watchdogs));
    }

    /** 不带请求体的 GET，比如拉取上游模型列表；响应体一次读完，不需要空闲超时。 */
    public UpstreamResponse get(Channel channel, ProtocolAdapter protocol, String path)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(channel.baseUrl() + path))
                .timeout(properties.streamResponseTimeout())
                .GET();
        protocol.applyUpstreamHeaders(b, channel.apiKey(), null);
        HttpResponse<InputStream> res = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        return new UpstreamResponse(res.statusCode(), res.headers(), res.body());
    }

    @PreDestroy
    void shutdown() {
        watchdogs.shutdownNow();
    }
}
