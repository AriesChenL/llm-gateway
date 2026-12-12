package com.lynn.gateway.upstream.sdk;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.protocol.Protocol;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class SdkClientCacheTest {

    @Test
    void cachesByBaseUrlApiKeyProxyAndReadTimeoutAndReleasesOwnedResourcesOnClose() {
        AtomicInteger created = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        OkHttpClient ownedHttp = new OkHttpClient();

        try (SdkClientCache<String> cache = new SdkClientCache<>(16, Duration.ofMinutes(5))) {
            Channel direct = channel(1L, "sk-a", null);
            Channel proxied = channel(2L, "sk-a", "http://127.0.0.1:7890");
            Channel otherKey = channel(3L, "sk-b", null);

            SdkClientCache.ClientFactory<String> factory = (_, _, proxy, _) -> {
                String instance = "client-" + created.incrementAndGet();
                AutoCloseable closeable = closed::incrementAndGet;
                return proxy == null
                        ? SdkClientCache.ManagedClient.of(instance, closeable)
                        : SdkClientCache.ManagedClient.of(instance, closeable, ownedHttp);
            };

            String c1 = cache.get(direct, "https://api.example.com", Duration.ofSeconds(30), factory);
            String c1Again = cache.get(direct, "https://api.example.com", Duration.ofSeconds(30), factory);
            assertThat(c1Again).isSameAs(c1);
            assertThat(created.get()).isEqualTo(1);

            // 不同超时、代理、API Key 必须隔离缓存
            String cTimeout = cache.get(direct, "https://api.example.com", Duration.ofSeconds(10), factory);
            String cProxy = cache.get(proxied, "https://api.example.com", Duration.ofSeconds(30), factory);
            String cOtherKey = cache.get(otherKey, "https://api.example.com", Duration.ofSeconds(30), factory);
            assertThat(cTimeout).isNotEqualTo(c1);
            assertThat(cProxy).isNotEqualTo(c1);
            assertThat(cOtherKey).isNotEqualTo(c1);
            assertThat(created.get()).isEqualTo(4);
            assertThat(cache.estimatedSize()).isEqualTo(4L);
        }

        // close() 后所有托管客户端及附带的代理 OkHttpClient 均已释放
        assertThat(closed.get()).isEqualTo(4);
        assertThat(ownedHttp.dispatcher().executorService().isShutdown()).isTrue();
    }

    private static Channel channel(long id, String apiKey, String proxyUrl) {
        return new Channel(id, "ch-" + id, Protocol.GEMINI.id(), "https://api.example.com",
                apiKey, proxyUrl, Map.of("m", "m"), 10, 1);
    }
}
