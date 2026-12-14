package com.lynn.gateway.upstream.sdk;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalListener;
import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.upstream.ProxyConfig;
import com.lynn.gateway.upstream.ProxySupport;
import java.time.Duration;
import okhttp3.OkHttpClient;

/**
 * 统一的厂商官方 SDK 客户端有界缓存（Caffeine，上限 128 条、10 分钟空闲淘汰）。
 *
 * <p>按 {@code (normalizedBaseUrl, apiKeyHash, proxyHash, readTimeoutMs)} 维度隔离不同渠道、凭据、代理与读超时，
 * 并在淘汰或关闭时统一安全释放 SDK 客户端及伴随创建的独立代理 {@link OkHttpClient} 连接池与线程池，防止资源泄漏。
 */
public final class SdkClientCache<T> implements AutoCloseable {
    public static final int DEFAULT_MAX_SIZE = 128;
    public static final Duration DEFAULT_EXPIRE_AFTER_ACCESS = Duration.ofMinutes(10);

    public record ClientKey(String baseUrl, String apiKeyHash, String proxyKey, long readTimeoutMs) {}

    public record ManagedClient<T>(T client, Runnable cleanup) {
        public static <T> ManagedClient<T> of(T client, AutoCloseable closeable) {
            return new ManagedClient<>(client, () -> closeQuietly(closeable));
        }

        public static <T> ManagedClient<T> of(T client, AutoCloseable closeable, OkHttpClient ownedHttp) {
            return new ManagedClient<>(client, () -> {
                closeQuietly(closeable);
                ProxySupport.closeQuietly(ownedHttp);
            });
        }

        void close() {
            if (cleanup != null) {
                try {
                    cleanup.run();
                } catch (Exception ignored) {
                    // ignore cleanup failure
                }
            }
        }
    }

    @FunctionalInterface
    public interface ClientFactory<T> {
        ManagedClient<T> create(String baseUrl, String apiKey, ProxyConfig proxy, long readTimeoutMs);
    }

    private final Cache<ClientKey, ManagedClient<T>> cache;

    public SdkClientCache() {
        this(DEFAULT_MAX_SIZE, DEFAULT_EXPIRE_AFTER_ACCESS);
    }

    public SdkClientCache(int maxSize, Duration expireAfterAccess) {
        this.cache = Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterAccess(expireAfterAccess)
                .executor(Runnable::run)
                .removalListener((RemovalListener<ClientKey, ManagedClient<T>>) (_, v, _) -> {
                    if (v != null) v.close();
                })
                .build();
    }

    public T get(Channel channel, String normalizedBaseUrl, Duration readTimeout, ClientFactory<T> factory) {
        long readMs = Math.max(1000L, readTimeout.toMillis());
        ProxyConfig proxy = ProxyConfig.parse(channel.proxyUrl());
        String proxyKey = proxy == null ? "" : Hashing.sha256Hex(proxy.canonicalUrl());
        ClientKey key = new ClientKey(normalizedBaseUrl, Hashing.sha256Hex(channel.apiKey()), proxyKey, readMs);
        return cache.get(key, k -> factory.create(k.baseUrl(), channel.apiKey(), proxy, k.readTimeoutMs())).client();
    }

    public long estimatedSize() {
        return cache.estimatedSize();
    }

    @Override
    public void close() {
        cache.invalidateAll();
        cache.cleanUp();
    }

    public static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Exception ignored) {
            // ignore shutdown error
        }
    }
}
