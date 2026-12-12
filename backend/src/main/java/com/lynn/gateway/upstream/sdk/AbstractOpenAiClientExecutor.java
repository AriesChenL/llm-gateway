package com.lynn.gateway.upstream.sdk;

import com.lynn.gateway.breaker.RetryAfter;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.upstream.ProxyConfig;
import com.lynn.gateway.upstream.ProxySupport;
import com.lynn.gateway.upstream.UpstreamProperties;
import com.lynn.gateway.upstream.UpstreamUrls;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.Timeout;
import com.openai.errors.OpenAIServiceException;
import com.openai.models.models.Model;
import com.openai.models.models.ModelListPage;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import okhttp3.OkHttpClient;

/**
 * 基于 OpenAI 官方 Java SDK（{@code com.openai:openai-java}）的共享客户端生命周期基类，
 * 供 Chat Completions（{@link AbstractOpenAiSdkExecutor}）与 Responses API（{@link OpenAiResponsesSdkExecutor}）共同复用：
 * 统一管理 {@link OpenAIClient} 与代理 {@link OkHttpClient} 缓存、{@code /models} 拉取以及异常到网关熔断口径的映射。
 */
public abstract class AbstractOpenAiClientExecutor implements VendorSdkExecutor {
    protected final UpstreamProperties properties;
    private final SdkClientCache<OpenAIClient> clientCache = new SdkClientCache<>();

    protected AbstractOpenAiClientExecutor(UpstreamProperties properties) {
        this.properties = properties;
    }

    /** 将渠道 baseUrl 归一化为 OpenAI SDK 所需的根地址；默认按 OpenAI 规范补全 /v1 且不重复拼接版本段。 */
    protected String resolveSdkBaseUrl(String baseUrl) {
        return UpstreamUrls.normalizeOpenAiSdkBaseUrl(baseUrl);
    }

    protected OpenAIClient clientFor(Channel channel, Duration readTimeout) {
        String sdkBaseUrl = resolveSdkBaseUrl(channel.baseUrl());
        return clientCache.get(channel, sdkBaseUrl, readTimeout, this::createOpenAiClient);
    }

    private SdkClientCache.ManagedClient<OpenAIClient> createOpenAiClient(
            String baseUrl, String apiKey, ProxyConfig proxy, long readTimeoutMs) {
        if (proxy == null) {
            OpenAIClient sdk = OpenAIOkHttpClient.builder()
                    .apiKey(apiKey)
                    .baseUrl(baseUrl)
                    .maxRetries(0)
                    .timeout(Timeout.builder()
                            .connect(properties.connectTimeout())
                            .read(Duration.ofMillis(readTimeoutMs))
                            .write(Duration.ofSeconds(30))
                            .request(Duration.ZERO)
                            .build())
                    .build();
            return SdkClientCache.ManagedClient.of(sdk, sdk::close);
        }
        OkHttpClient customHttp = ProxySupport.newOkHttpClient(
                proxy,
                properties.connectTimeout(),
                Duration.ofMillis(readTimeoutMs),
                Duration.ofSeconds(30),
                false);
        OpenAIClient sdk = OpenAIOkHttpClient.builder()
                .apiKey(apiKey)
                .baseUrl(baseUrl)
                .maxRetries(0)
                .okHttpClient(customHttp)
                .build();
        return SdkClientCache.ManagedClient.of(sdk, sdk::close, customHttp);
    }

    @Override
    public List<String> listModels(Channel channel) throws SdkInvocationException {
        OpenAIClient client = clientFor(channel, properties.streamResponseTimeout());
        try {
            ModelListPage page = client.models().list();
            List<String> ids = new ArrayList<>();
            for (Model m : page.data().orElse(List.of())) {
                m.id().filter(s -> !s.isBlank()).ifPresent(ids::add);
            }
            return ids;
        } catch (OpenAIServiceException e) {
            throw toServiceException(e);
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    @Override
    public void close() {
        clientCache.close();
    }

    protected static SdkInvocationException toServiceException(OpenAIServiceException e) {
        String retryHeader = e.headers()
                .flatMap(h -> h.values("retry-after").stream().findFirst())
                .orElse(null);
        Duration retryAfter = RetryAfter.parse(retryHeader, Instant.now());
        String body = e.body().toString();
        return SdkInvocationException.httpStatus(e.statusCode(), body, retryAfter, e);
    }

    protected static SdkInvocationException translateRuntime(RuntimeException e) {
        if (e.getCause() instanceof OpenAIServiceException se) return toServiceException(se);
        return SdkInvocationException.fromNetworkError(e);
    }
}
