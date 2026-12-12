package com.lynn.gateway.upstream.sdk;

import ai.z.openapi.ZaiClient;
import ai.z.openapi.core.config.ZaiConfig;
import ai.z.openapi.core.token.HttpRequestInterceptor;
import ai.z.openapi.service.model.ChatCompletionCreateParams;
import ai.z.openapi.service.model.ChatCompletionResponse;
import ai.z.openapi.service.model.ChatError;
import ai.z.openapi.service.model.ChatFunction;
import ai.z.openapi.service.model.ChatFunctionCall;
import ai.z.openapi.service.model.ChatMessage;
import ai.z.openapi.service.model.ChatMessageRole;
import ai.z.openapi.service.model.ChatTool;
import ai.z.openapi.service.model.Choice;
import ai.z.openapi.service.model.Delta;
import ai.z.openapi.service.model.ImageUrl;
import ai.z.openapi.service.model.MessageContent;
import ai.z.openapi.service.model.ModelData;
import ai.z.openapi.service.model.ToolCalls;
import ai.z.openapi.service.model.Usage;
import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.protocol.GlmChatAdapter;
import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.CanonicalTool;
import com.lynn.gateway.protocol.ir.CanonicalUsage;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import com.lynn.gateway.upstream.ProxyConfig;
import com.lynn.gateway.upstream.ProxySupport;
import com.lynn.gateway.upstream.UpstreamClient;
import com.lynn.gateway.upstream.UpstreamProperties;
import com.lynn.gateway.upstream.UpstreamResponse;
import com.lynn.gateway.upstream.UpstreamUrls;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import org.springframework.stereotype.Component;
import retrofit2.Retrofit;
import retrofit2.adapter.rxjava3.RxJava3CallAdapterFactory;
import retrofit2.converter.jackson.JacksonConverterFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 智谱 GLM BigModel v4 官方 Java SDK（{@code ai.z.openapi:zai-sdk}）执行器。
 *
 * <ul>
 *   <li>使用 {@link ZaiClient} 指向 BigModel v4（如 {@code https://open.bigmodel.cn/api/paas/v4/}），绝不拼多余 {@code /v1}</li>
 *   <li>直接透传官方 {@code Authorization: Bearer} 鉴权，完整保留 {@code reasoning_content}、工具调用与缓存 token 统计</li>
 *   <li>模型列表探测使用 {@code /models} 并在 BigModel v4 返回 404/405 时给出清晰友好提示</li>
 * </ul>
 */
@Component
public class GlmSdkExecutor implements VendorSdkExecutor {
    private static final int ERROR_SNIPPET = 500;

    private final UpstreamProperties properties;
    private final UpstreamClient upstreamClient;
    private final GlmChatAdapter glmAdapter;
    private final JsonMapper json;
    private final SdkClientCache<ZaiClient> clientCache = new SdkClientCache<>();

    public GlmSdkExecutor(UpstreamProperties properties, UpstreamClient upstreamClient,
                          GlmChatAdapter glmAdapter, JsonMapper json) {
        this.properties = properties;
        this.upstreamClient = upstreamClient;
        this.glmAdapter = glmAdapter;
        this.json = json;
    }

    @Override
    public Protocol protocol() {
        return Protocol.GLM;
    }

    /** Retrofit / ZaiClient 要求 baseUrl 以单斜杠结尾，且绝不额外追加 /v1。 */
    public static String normalizeBaseUrl(String baseUrl) {
        return UpstreamUrls.stripTrailingSlashes(baseUrl) + "/";
    }

    @Override
    public CanonicalResponse complete(Channel channel, CanonicalRequest request, HttpServletRequest clientRequest)
            throws SdkInvocationException {
        ZaiClient client = clientFor(channel, properties.nonStreamResponseTimeout());
        ChatCompletionCreateParams params = buildParams(request, false);
        try {
            ChatCompletionResponse response = client.chat().createChatCompletion(params);
            if (!response.isSuccess() || response.getData() == null) {
                throw toInvocationException(response);
            }
            return decodeResponse(response.getData(), request.model());
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    @Override
    public void stream(Channel channel, CanonicalRequest request, HttpServletRequest clientRequest,
                       SdkStreamCallback callback) throws SdkInvocationException, IOException {
        ZaiClient client = clientFor(channel, properties.idleTimeout());
        ChatCompletionCreateParams params = buildParams(request, true);
        ChatCompletionResponse response;
        try {
            response = client.chat().createChatCompletion(params);
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
        if (!response.isSuccess() || response.getFlowable() == null) {
            throw toInvocationException(response);
        }

        boolean started = false;
        boolean finished = false;
        boolean sawToolCalls = false;
        Map<Integer, String> toolIds = new HashMap<>();
        Map<Integer, String> toolNames = new HashMap<>();

        try {
            for (ModelData chunk : response.getFlowable().blockingIterable()) {
                if (chunk == null) continue;
                if (!started) {
                    String id = chunk.getId() != null && !chunk.getId().isBlank() ? chunk.getId() : "glm-" + shortId();
                    callback.onEvent(new CanonicalStreamEvent.MessageStart(id, request.model()));
                    started = true;
                }

                List<Choice> choices = chunk.getChoices();
                if (choices != null && !choices.isEmpty()) {
                    Choice choice = choices.getFirst();
                    Delta delta = choice.getDelta();
                    if (delta != null) {
                        if (delta.getReasoningContent() != null && !delta.getReasoningContent().isEmpty()) {
                            callback.onEvent(new CanonicalStreamEvent.ReasoningDelta(delta.getReasoningContent()));
                        }
                        if (delta.getContent() != null && !delta.getContent().isEmpty()) {
                            callback.onEvent(new CanonicalStreamEvent.TextDelta(delta.getContent()));
                        }
                        List<ToolCalls> toolCalls = delta.getTool_calls();
                        if (toolCalls != null) {
                            for (int i = 0; i < toolCalls.size(); i++) {
                                ToolCalls tc = toolCalls.get(i);
                                if (tc == null) continue;
                                sawToolCalls = true;
                                String tcId = tc.getId() != null ? tc.getId() : "";
                                String name = tc.getFunction() != null && tc.getFunction().getName() != null
                                        ? tc.getFunction().getName() : "";
                                if (!tcId.isEmpty()) toolIds.put(i, tcId);
                                if (!name.isEmpty()) toolNames.put(i, name);
                                if (!tcId.isEmpty() || !name.isEmpty()) {
                                    String resolvedId = toolIds.computeIfAbsent(i, _ -> "call_" + shortId());
                                    callback.onEvent(new CanonicalStreamEvent.ToolCallStart(i, resolvedId, toolNames.getOrDefault(i, "")));
                                }
                                if (tc.getFunction() != null && tc.getFunction().getArguments() != null) {
                                    com.fasterxml.jackson.databind.JsonNode argsNode = tc.getFunction().getArguments();
                                    String argsDelta = argsNode.isTextual() ? argsNode.asText() : argsNode.toString();
                                    if (!argsDelta.isEmpty()) {
                                        String resolvedId = toolIds.computeIfAbsent(i, _ -> "call_" + shortId());
                                        callback.onEvent(new CanonicalStreamEvent.ToolCallArgsDelta(
                                                i, resolvedId, toolNames.getOrDefault(i, ""), argsDelta));
                                    }
                                }
                            }
                        }
                    }

                    String finishReason = choice.getFinishReason();
                    if (finishReason != null && !finishReason.isBlank() && !finished) {
                        if (chunk.getUsage() != null) {
                            callback.onEvent(new CanonicalStreamEvent.UsageDelta(decodeUsage(chunk.getUsage())));
                        }
                        finished = true;
                        callback.onEvent(new CanonicalStreamEvent.MessageEnd(mapFinishReason(finishReason, sawToolCalls)));
                        continue;
                    }
                }

                if (chunk.getUsage() != null) {
                    callback.onEvent(new CanonicalStreamEvent.UsageDelta(decodeUsage(chunk.getUsage())));
                }
            }
            if (!finished) {
                callback.onEvent(new CanonicalStreamEvent.MessageEnd(sawToolCalls ? StopReason.TOOL_CALLS : StopReason.STOP));
            }
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    /** BigModel v4 官方 SDK 未提供 /models 接口，这里直接探测 /models 并对 404/405 给出清晰友好提示。 */
    @Override
    public List<String> listModels(Channel channel) throws SdkInvocationException {
        try {
            UpstreamResponse res = upstreamClient.get(channel, glmAdapter, glmAdapter.modelsPath());
            byte[] body;
            try (InputStream in = res.body()) {
                body = in.readAllBytes();
            }
            if (res.status() / 100 != 2) {
                String snippet = new String(body, 0, Math.min(body.length, ERROR_SNIPPET), StandardCharsets.UTF_8);
                throw SdkInvocationException.httpStatus(
                        res.status(), glmAdapter.formatUpstreamModelsError(res.status(), snippet), null, null);
            }
            return glmAdapter.parseModelIds(json.readTree(body));
        } catch (IOException e) {
            throw SdkInvocationException.fromNetworkError(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw SdkInvocationException.networkFailure(CallOutcome.Failure.CONNECT, "interrupted", e);
        }
    }

    @Override
    public void close() {
        clientCache.close();
    }

    private ZaiClient clientFor(Channel channel, Duration readTimeout) {
        String baseUrl = normalizeBaseUrl(channel.baseUrl());
        return clientCache.get(channel, baseUrl, readTimeout, this::createZaiClient);
    }

    private SdkClientCache.ManagedClient<ZaiClient> createZaiClient(
            String baseUrl, String apiKey, ProxyConfig proxy, long readTimeoutMs) {
        int readMs = (int) Math.min(Integer.MAX_VALUE, readTimeoutMs);
        int connectMs = Math.clamp(properties.connectTimeout().toMillis(), 1000, Integer.MAX_VALUE);
        ZaiConfig config = ZaiConfig.builder()
                .apiKey(apiKey)
                .baseUrl(baseUrl)
                .disableTokenCache(true)
                .connectionPoolMaxIdleConnections(8)
                .connectionPoolKeepAliveDuration(1L)
                .connectionPoolTimeUnit(TimeUnit.MINUTES)
                .requestTimeOut(0)
                .connectTimeout(connectMs)
                .readTimeout(readMs)
                .writeTimeout(30_000)
                .timeOutTimeUnit(TimeUnit.MILLISECONDS)
                .build();
        ZaiClient client = proxy == null ? new ZaiClient(config) : new ProxiedZaiClient(config, proxy);
        return SdkClientCache.ManagedClient.of(client, client::close);
    }

    private static ChatCompletionCreateParams buildParams(CanonicalRequest request, boolean stream) {
        List<ChatMessage> messages = new ArrayList<>();
        for (CanonicalMessage sys : request.systemMessages()) {
            String text = sys.joinedText();
            if (!text.isEmpty()) {
                messages.add(ChatMessage.builder().role(ChatMessageRole.SYSTEM.value()).content(text).build());
            }
        }
        for (CanonicalMessage msg : request.messages()) {
            switch (msg.role()) {
                case SYSTEM -> {
                    String text = msg.joinedText();
                    if (!text.isEmpty()) {
                        messages.add(ChatMessage.builder().role(ChatMessageRole.SYSTEM.value()).content(text).build());
                    }
                }
                case USER -> addUserMessage(messages, msg);
                case ASSISTANT -> addAssistantMessage(messages, msg);
                case TOOL -> {
                    for (ContentPart part : msg.parts()) {
                        if (part instanceof ContentPart.ToolResultPart tr) {
                            messages.add(ChatMessage.builder()
                                    .role("tool")
                                    .toolCallId(tr.toolCallId() != null ? tr.toolCallId() : "")
                                    .content(tr.content())
                                    .build());
                        }
                    }
                }
            }
        }

        ChatCompletionCreateParams.ChatCompletionCreateParamsBuilder<?, ?> b = ChatCompletionCreateParams.builder()
                .model(request.model())
                .messages(messages)
                .stream(stream);

        if (request.temperature() != null) b.temperature(request.temperature().floatValue());
        if (request.topP() != null) b.topP(request.topP().floatValue());
        if (request.maxTokens() != null) b.maxTokens(request.maxTokens());
        if (!request.stopSequences().isEmpty()) b.stop(request.stopSequences());

        if (!request.tools().isEmpty()) {
            List<ChatTool> tools = new ArrayList<>();
            for (CanonicalTool t : request.tools()) {
                ChatFunction fn = ChatFunction.builder()
                        .name(t.name())
                        .description(t.description())
                        .parameters(SdkJsonBridge.toMap(t.parametersSchema()))
                        .build();
                tools.add(ChatTool.builder().type("function").function(fn).build());
            }
            b.tools(tools);
        }

        if (request.toolChoice() != null) {
            switch (request.toolChoice().mode()) {
                case AUTO -> b.toolChoice("auto");
                case NONE -> b.toolChoice("none");
                case REQUIRED -> b.toolChoice("required");
                case SPECIFIC -> b.toolChoice(Map.of(
                        "type", "function",
                        "function", Map.of("name", request.toolChoice().toolName())));
            }
        }

        return b.build();
    }

    private static void addUserMessage(List<ChatMessage> messages, CanonicalMessage msg) {
        List<ContentPart> regular = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            if (part instanceof ContentPart.ToolResultPart tr) {
                messages.add(ChatMessage.builder()
                        .role("tool")
                        .toolCallId(tr.toolCallId() != null ? tr.toolCallId() : "")
                        .content(tr.content())
                        .build());
            } else {
                regular.add(part);
            }
        }
        if (regular.isEmpty()) return;
        if (regular.size() == 1 && regular.getFirst() instanceof ContentPart.TextPart(String text)) {
            messages.add(ChatMessage.builder().role(ChatMessageRole.USER.value()).content(text).build());
            return;
        }
        List<MessageContent> contents = new ArrayList<>();
        for (ContentPart part : regular) {
            switch (part) {
                case ContentPart.TextPart t -> contents.add(MessageContent.builder().type("text").text(t.text()).build());
                case ContentPart.ImagePart img -> {
                    String url = img.resolveUrl();
                    if (url != null && !url.isEmpty()) {
                        contents.add(MessageContent.builder()
                                .type("image_url")
                                .imageUrl(ImageUrl.builder().url(url).build())
                                .build());
                    }
                }
                default -> {}
            }
        }
        if (!contents.isEmpty()) {
            messages.add(ChatMessage.builder().role(ChatMessageRole.USER.value()).content(contents).build());
        }
    }

    private static void addAssistantMessage(List<ChatMessage> messages, CanonicalMessage msg) {
        StringBuilder text = new StringBuilder();
        List<ToolCalls> toolCalls = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            switch (part) {
                case ContentPart.TextPart t -> text.append(t.text());
                case ContentPart.ToolCallPart tc -> {
                    ChatFunctionCall fn = ChatFunctionCall.builder()
                            .name(tc.name())
                            .arguments(SdkJsonBridge.toJackson2(tc.arguments()))
                            .build();
                    toolCalls.add(ToolCalls.builder()
                            .id(tc.id() != null && !tc.id().isEmpty() ? tc.id() : "call_" + shortId())
                            .type("function")
                            .function(fn)
                            .build());
                }
                default -> {}
            }
        }
        ChatMessage.ChatMessageBuilder mb = ChatMessage.builder().role(ChatMessageRole.ASSISTANT.value());
        if (!text.isEmpty() || toolCalls.isEmpty()) mb.content(text.toString());
        if (!toolCalls.isEmpty()) mb.toolCalls(toolCalls);
        messages.add(mb.build());
    }

    private static CanonicalResponse decodeResponse(ModelData data, String externalModel) {
        String id = data.getId() != null && !data.getId().isBlank() ? data.getId() : "glm-" + shortId();
        List<ContentPart> parts = new ArrayList<>();
        StopReason stopReason = StopReason.STOP;

        List<Choice> choices = data.getChoices();
        if (choices != null && !choices.isEmpty()) {
            Choice choice = choices.getFirst();
            ChatMessage msg = choice.getMessage();
            boolean hasTools = false;
            if (msg != null) {
                if (msg.getReasoningContent() != null && !msg.getReasoningContent().isEmpty()) {
                    parts.add(new ContentPart.ReasoningPart(msg.getReasoningContent()));
                }
                if (msg.getContent() != null) {
                    String text = String.valueOf(msg.getContent());
                    if (!text.isEmpty()) parts.add(new ContentPart.TextPart(text));
                }
                if (msg.getToolCalls() != null) {
                    for (ToolCalls tc : msg.getToolCalls()) {
                        if (tc == null || tc.getFunction() == null) continue;
                        hasTools = true;
                        String tcId = tc.getId() != null && !tc.getId().isBlank() ? tc.getId() : "call_" + shortId();
                        String name = tc.getFunction().getName() != null ? tc.getFunction().getName() : "";
                        com.fasterxml.jackson.databind.JsonNode rawArgs = tc.getFunction().getArguments();
                        JsonNode args = rawArgs == null ? SdkJsonBridge.parseObjectOrWrap("{}")
                                : rawArgs.isTextual() ? SdkJsonBridge.parseObjectOrWrap(rawArgs.asText())
                                : SdkJsonBridge.fromJackson2(rawArgs);
                        parts.add(new ContentPart.ToolCallPart(tcId, name, args));
                    }
                }
            }
            stopReason = mapFinishReason(choice.getFinishReason(), hasTools);
        }

        CanonicalUsage usage = data.getUsage() != null ? decodeUsage(data.getUsage()) : CanonicalUsage.EMPTY;
        return new CanonicalResponse(id, externalModel, parts, stopReason, usage);
    }

    private static CanonicalUsage decodeUsage(Usage u) {
        long prompt = Math.max(0, u.getPromptTokens());
        long completion = Math.max(0, u.getCompletionTokens());
        long cached = u.getPromptTokensDetails() != null ? Math.max(0, u.getPromptTokensDetails().getCachedTokens()) : 0L;
        long reasoning = u.getCompletionTokensDetails() != null
                ? Math.max(0, u.getCompletionTokensDetails().getReasoningTokens()) : 0L;
        long input = Math.max(0L, prompt - cached);
        return new CanonicalUsage(input, completion, cached, 0L, reasoning);
    }

    private static StopReason mapFinishReason(String reason, boolean hasTools) {
        if (hasTools && (reason == null || reason.isEmpty() || "stop".equals(reason))) {
            return StopReason.TOOL_CALLS;
        }
        return switch (reason == null ? "" : reason) {
            case "length" -> StopReason.LENGTH;
            case "tool_calls" -> StopReason.TOOL_CALLS;
            case "sensitive" -> StopReason.CONTENT_FILTER;
            case "stop", "" -> StopReason.STOP;
            default -> StopReason.OTHER;
        };
    }

    private static SdkInvocationException toInvocationException(ChatCompletionResponse response) {
        int code = response.getCode();
        int httpStatus = code >= 400 && code < 600 ? code : 502;
        ChatError err = response.getError();
        String msg;
        if (err != null && err.getMessage() != null && !err.getMessage().isBlank()) {
            msg = err.getCode() != null ? "[" + err.getCode() + "] " + err.getMessage() : err.getMessage();
        } else if (response.getMsg() != null && !response.getMsg().isBlank()) {
            msg = response.getMsg();
        } else {
            msg = "Zhipu BigModel SDK request failed (code=" + code + ")";
        }
        return SdkInvocationException.httpStatus(httpStatus, msg, null, null);
    }

    private static SdkInvocationException translateRuntime(RuntimeException e) {
        return SdkInvocationException.fromNetworkError(e);
    }

    private static String shortId() {
        return SdkJsonBridge.shortId();
    }

    /**
     * 为智谱 {@link ZaiClient} 注入带代理配置的 OkHttpClient 与 Retrofit 实例
     * （{@code zai-sdk:0.3.5} 的 {@link ZaiConfig} 未原生暴露代理字段，而 {@code ChatServiceImpl} 完全经由 {@link #retrofit()} 发起调用）。
     */
    private static final class ProxiedZaiClient extends ZaiClient {
        private final OkHttpClient proxiedHttpClient;
        private final Retrofit proxiedRetrofit;

        ProxiedZaiClient(ZaiConfig config, ProxyConfig proxy) {
            super(config);
            // 立即释放父类构造出的直连客户端，避免闲置连接池与线程池残留
            ProxySupport.closeQuietly(this.httpClient);

            TimeUnit unit = config.getTimeOutTimeUnit() != null ? config.getTimeOutTimeUnit() : TimeUnit.MILLISECONDS;
            OkHttpClient.Builder okBuilder = new OkHttpClient.Builder()
                    .addInterceptor(new HttpRequestInterceptor(config))
                    .retryOnConnectionFailure(false)
                    .callTimeout(0, TimeUnit.SECONDS)
                    .connectTimeout(config.getConnectTimeout() != null ? config.getConnectTimeout() : 10_000, unit)
                    .readTimeout(config.getReadTimeout() != null ? config.getReadTimeout() : 600_000, unit)
                    .writeTimeout(config.getWriteTimeout() != null ? config.getWriteTimeout() : 30_000, unit)
                    .connectionPool(new ConnectionPool(
                            config.getConnectionPoolMaxIdleConnections(),
                            config.getConnectionPoolKeepAliveDuration(),
                            config.getConnectionPoolTimeUnit()));
            ProxySupport.applyProxy(okBuilder, proxy);
            this.proxiedHttpClient = okBuilder.build();
            this.proxiedRetrofit = new Retrofit.Builder()
                    .baseUrl(config.getBaseUrl())
                    .client(this.proxiedHttpClient)
                    .addConverterFactory(JacksonConverterFactory.create(mapper))
                    .addCallAdapterFactory(RxJava3CallAdapterFactory.create())
                    .build();
        }

        @Override
        public Retrofit retrofit() {
            return proxiedRetrofit;
        }

        @Override
        public void close() {
            ProxySupport.closeQuietly(proxiedHttpClient);
        }
    }
}
