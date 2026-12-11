package com.lynn.gateway.upstream;

import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.protocol.ProtocolAdapter;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.springframework.stereotype.Component;

/** 向一个渠道发送一次请求，返回尚未读取的响应流。 */
@Component
public class UpstreamClient {
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    public HttpResponse<InputStream> send(Channel channel, ProtocolAdapter protocol, byte[] body,
                                          HttpServletRequest client) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(channel.baseUrl() + protocol.path()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        protocol.applyUpstreamHeaders(b, channel.apiKey(), client);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
    }
}
