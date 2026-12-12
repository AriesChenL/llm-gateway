package com.lynn.gateway.upstream.sdk;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.RequestOptions;
import com.anthropic.core.Timeout;
import com.anthropic.core.http.Headers;
import com.anthropic.core.http.HttpClient;
import com.anthropic.core.http.HttpMethod;
import com.anthropic.core.http.HttpRequest;
import com.anthropic.core.http.HttpRequestBody;
import com.anthropic.core.http.HttpResponse;
import com.anthropic.core.http.ProxyAuthenticator;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.messages.Base64ImageSource;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.ImageBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageDeltaUsage;
import com.anthropic.models.messages.RawContentBlockDelta;
import com.anthropic.models.messages.RawContentBlockDeltaEvent;
import com.anthropic.models.messages.RawContentBlockStartEvent;
import com.anthropic.models.messages.RawMessageDeltaEvent;
import com.anthropic.models.messages.RawMessageStartEvent;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolChoice;
import com.anthropic.models.messages.ToolChoiceAny;
import com.anthropic.models.messages.ToolChoiceAuto;
import com.anthropic.models.messages.ToolChoiceNone;
import com.anthropic.models.messages.ToolChoiceTool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlock;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.anthropic.models.messages.UrlImageSource;
import com.anthropic.models.messages.Usage;
import com.anthropic.models.models.ModelInfo;
import com.anthropic.models.models.ModelListPage;
import com.lynn.gateway.breaker.RetryAfter;
import com.lynn.gateway.domain.Channel;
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
import com.lynn.gateway.upstream.UpstreamProperties;
import com.lynn.gateway.upstream.UpstreamUrls;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSink;
import org.jetbrains.annotations.NotNull;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Anthropic 官方 Java SDK（{@code com.anthropic:anthropic-java}）执行器。
 *
 * <ul>
 *   <li>通过 {@link AnthropicClient#messages()} 与 {@link AnthropicClient#models()} 发起原生请求</li>
 *   <li>自动处理 {@code x-api-key}、{@code anthropic-version} 与 {@code anthropic-beta} 头</li>
 *   <li>SDK 重试次数置 0，交由网关熔断器与容灾链路统一控制</li>
 * </ul>
 */
@Component
public class AnthropicSdkExecutor implements VendorSdkExecutor {
    private static final int DEFAULT_MAX_TOKENS = 4096;

    private final UpstreamProperties properties;
    private final SdkClientCache<AnthropicClient> clientCache = new SdkClientCache<>();

    public AnthropicSdkExecutor(UpstreamProperties properties) {
        this.properties = properties;
    }

    @Override
    public Protocol protocol() {
        return Protocol.ANTHROPIC;
    }

    /** Anthropic SDK 会在 baseUrl 后直接拼 /v1/messages 与 /v1/models，若用户误贴了末尾 /v1 则剥离防重复。 */
    public static String normalizeBaseUrl(String baseUrl) {
        return UpstreamUrls.stripTrailingV1(baseUrl);
    }

    @Override
    public CanonicalResponse complete(Channel channel, CanonicalRequest request, HttpServletRequest clientRequest)
            throws SdkInvocationException {
        AnthropicClient client = clientFor(channel, properties.nonStreamResponseTimeout());
        MessageCreateParams params = buildParams(request, clientRequest);
        try {
            Message msg = client.messages().create(params);
            return decodeResponse(msg, request.model());
        } catch (AnthropicServiceException e) {
            throw toServiceException(e);
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    @Override
    public void stream(Channel channel, CanonicalRequest request, HttpServletRequest clientRequest,
                       SdkStreamCallback callback) throws SdkInvocationException, IOException {
        AnthropicClient client = clientFor(channel, properties.idleTimeout());
        MessageCreateParams params = buildParams(request, clientRequest);

        record ToolMeta(int toolIndex, String id, String name) {}
        Map<Long, ToolMeta> blockTools = new HashMap<>();
        int nextToolIndex = 0;
        boolean finished = false;
        boolean sawToolCalls = false;
        long inputTokens = 0;
        long cacheReadTokens = 0;
        long cacheWriteTokens = 0;

        try (StreamResponse<RawMessageStreamEvent> stream = client.messages().createStreaming(params)) {
            var it = stream.stream().iterator();
            while (it.hasNext()) {
                RawMessageStreamEvent ev = it.next();
                if (ev.isMessageStart()) {
                    RawMessageStartEvent start = ev.asMessageStart();
                    Message msg = start.message();
                    String id = !msg.id().isBlank() ? msg.id() : "msg_" + shortId();
                    callback.onEvent(new CanonicalStreamEvent.MessageStart(id, request.model()));
                    Usage u = msg.usage();
                    inputTokens = u.inputTokens();
                    long outputTokens = u.outputTokens();
                    cacheReadTokens = u.cacheReadInputTokens().orElse(0L);
                    cacheWriteTokens = u.cacheCreationInputTokens().orElse(0L);
                    callback.onEvent(new CanonicalStreamEvent.UsageDelta(
                            new CanonicalUsage(inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, 0)));
                } else if (ev.isContentBlockStart()) {
                    RawContentBlockStartEvent cbs = ev.asContentBlockStart();
                    RawContentBlockStartEvent.ContentBlock block = cbs.contentBlock();
                    if (block.isToolUse()) {
                        sawToolCalls = true;
                        ToolUseBlock tu = block.asToolUse();
                        String id = !tu.id().isBlank() ? tu.id() : "toolu_" + shortId();
                        int toolIdx = nextToolIndex++;
                        blockTools.put(cbs.index(), new ToolMeta(toolIdx, id, tu.name()));
                        callback.onEvent(new CanonicalStreamEvent.ToolCallStart(toolIdx, id, tu.name()));
                    }
                } else if (ev.isContentBlockDelta()) {
                    RawContentBlockDeltaEvent cbd = ev.asContentBlockDelta();
                    RawContentBlockDelta delta = cbd.delta();
                    if (delta.isText()) {
                        String text = delta.asText().text();
                        if (!text.isEmpty()) {
                            callback.onEvent(new CanonicalStreamEvent.TextDelta(text));
                        }
                    } else if (delta.isThinking()) {
                        String thinking = delta.asThinking().thinking();
                        if (!thinking.isEmpty()) {
                            callback.onEvent(new CanonicalStreamEvent.ReasoningDelta(thinking));
                        }
                    } else if (delta.isInputJson()) {
                        String partial = delta.asInputJson().partialJson();
                        ToolMeta meta = blockTools.get(cbd.index());
                        if (meta != null && !partial.isEmpty()) {
                            callback.onEvent(new CanonicalStreamEvent.ToolCallArgsDelta(
                                    meta.toolIndex(), meta.id(), meta.name(), partial));
                        }
                    }
                } else if (ev.isMessageDelta()) {
                    RawMessageDeltaEvent md = ev.asMessageDelta();
                    MessageDeltaUsage du = md.usage();
                    if (du.inputTokens().isPresent()) inputTokens = du.inputTokens().get();
                    long outputTokens = du.outputTokens();
                    if (du.cacheReadInputTokens().isPresent()) cacheReadTokens = du.cacheReadInputTokens().get();
                    if (du.cacheCreationInputTokens().isPresent()) cacheWriteTokens = du.cacheCreationInputTokens().get();
                    callback.onEvent(new CanonicalStreamEvent.UsageDelta(
                            new CanonicalUsage(inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, 0)));
                    String stop = md.delta().stopReason().map(Object::toString).orElse("");
                    if (!stop.isEmpty() && !finished) {
                        finished = true;
                        callback.onEvent(new CanonicalStreamEvent.MessageEnd(mapStopReason(stop, sawToolCalls)));
                    }
                } else if (ev.isMessageStop() && !finished) {
                    finished = true;
                    callback.onEvent(new CanonicalStreamEvent.MessageEnd(sawToolCalls ? StopReason.TOOL_CALLS : StopReason.STOP));
                }
            }
            if (!finished) {
                callback.onEvent(new CanonicalStreamEvent.MessageEnd(sawToolCalls ? StopReason.TOOL_CALLS : StopReason.STOP));
            }
        } catch (AnthropicServiceException e) {
            throw toServiceException(e);
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    @Override
    public List<String> listModels(Channel channel) throws SdkInvocationException {
        AnthropicClient client = clientFor(channel, properties.streamResponseTimeout());
        try {
            ModelListPage page = client.models().list();
            List<String> ids = new ArrayList<>();
            for (ModelInfo info : page.data()) {
                if (!info.id().isBlank()) ids.add(info.id());
            }
            return ids;
        } catch (AnthropicServiceException e) {
            throw toServiceException(e);
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    @Override
    public void close() {
        clientCache.close();
    }

    private AnthropicClient clientFor(Channel channel, Duration readTimeout) {
        String baseUrl = normalizeBaseUrl(channel.baseUrl());
        return clientCache.get(channel, baseUrl, readTimeout, this::createAnthropicClient);
    }

    private SdkClientCache.ManagedClient<AnthropicClient> createAnthropicClient(
            String baseUrl, String apiKey, ProxyConfig proxy, long readTimeoutMs) {
        AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder()
                .apiKey(apiKey)
                .putHeader("x-api-key", apiKey)
                .baseUrl(baseUrl)
                .maxRetries(0)
                .timeout(Timeout.builder()
                        .connect(properties.connectTimeout())
                        .read(Duration.ofMillis(readTimeoutMs))
                        .write(Duration.ofSeconds(30))
                        .request(Duration.ZERO)
                        .build());
        if (proxy == null) {
            AnthropicClient sdk = builder.build();
            return SdkClientCache.ManagedClient.of(sdk, sdk::close);
        }
        if (proxy.scheme() == ProxyConfig.Scheme.HTTP) {
            builder.proxy(proxy.toJavaProxy());
            if (proxy.hasCredentials()) {
                builder.proxyAuthenticator(ProxyAuthenticator.basic(
                        proxy.username(), proxy.password() == null ? "" : proxy.password()));
            }
            AnthropicClient sdk = builder.build();
            return SdkClientCache.ManagedClient.of(sdk, sdk::close);
        }
        // HTTPS 代理与 SOCKS5 / SOCKS5h（含独立账号密码）通过定制 OkHttpClient 适配到 Anthropic HttpClient
        AnthropicClient base = builder.build();
        OkHttpClient customHttp = ProxySupport.newOkHttpClient(
                proxy,
                properties.connectTimeout(),
                Duration.ofMillis(readTimeoutMs),
                Duration.ofSeconds(30),
                false);
        AnthropicClient proxied = base.withOptions(opts -> opts.httpClient(new OkHttpAnthropicHttpClient(customHttp)));
        SdkClientCache.closeQuietly(base.options().httpClient());
        return SdkClientCache.ManagedClient.of(proxied, proxied::close, customHttp);
    }

    private static MessageCreateParams buildParams(CanonicalRequest request, HttpServletRequest clientRequest) {
        MessageCreateParams.Builder b = MessageCreateParams.builder()
                .model(request.model())
                .maxTokens(request.maxTokens() != null ? request.maxTokens().longValue() : DEFAULT_MAX_TOKENS);

        String sys = request.joinedSystemText();
        if (!sys.isEmpty()) b.system(sys);

        if (request.temperature() != null) b.putAdditionalBodyProperty("temperature", JsonValue.from(request.temperature()));
        if (request.topP() != null) b.putAdditionalBodyProperty("top_p", JsonValue.from(request.topP()));
        if (!request.stopSequences().isEmpty()) b.stopSequences(request.stopSequences());

        // 合并连续同角色消息（如 OpenAI 多条 role=tool 合并入 Anthropic 同一个 user 消息）
        boolean pendingAssistant = false;
        boolean hasPending = false;
        List<ContentBlockParam> pendingBlocks = new ArrayList<>();
        for (CanonicalMessage msg : request.messages()) {
            if (msg.role() == CanonicalMessage.Role.SYSTEM) continue;
            boolean isAssistant = msg.role() == CanonicalMessage.Role.ASSISTANT;
            List<ContentBlockParam> blocks = encodeBlocks(msg);
            if (blocks.isEmpty()) continue;

            if (hasPending && isAssistant == pendingAssistant) {
                pendingBlocks.addAll(blocks);
            } else {
                if (hasPending && !pendingBlocks.isEmpty()) {
                    addMergedMessage(b, pendingAssistant, List.copyOf(pendingBlocks));
                }
                pendingAssistant = isAssistant;
                hasPending = true;
                pendingBlocks = new ArrayList<>(blocks);
            }
        }
        if (hasPending && !pendingBlocks.isEmpty()) {
            addMergedMessage(b, pendingAssistant, List.copyOf(pendingBlocks));
        }

        for (CanonicalTool t : request.tools()) {
            Tool.InputSchema.Builder schemaBuilder = Tool.InputSchema.builder();
            if (t.parametersSchema() != null && t.parametersSchema().isObject()) {
                JsonNode props = t.parametersSchema().get("properties");
                if (props != null && props.isObject()) {
                    Tool.InputSchema.Properties.Builder pb = Tool.InputSchema.Properties.builder();
                    for (Map.Entry<String, JsonNode> e : props.properties()) {
                        pb.putAdditionalProperty(e.getKey(), JsonValue.fromJsonNode(SdkJsonBridge.toJackson2(e.getValue())));
                    }
                    schemaBuilder.properties(pb.build());
                }
                JsonNode req = t.parametersSchema().get("required");
                if (req != null && req.isArray()) {
                    List<String> reqFields = new ArrayList<>();
                    for (JsonNode r : req) if (r.isString()) reqFields.add(r.asString());
                    if (!reqFields.isEmpty()) schemaBuilder.required(reqFields);
                }
            }
            Tool.Builder tb = Tool.builder()
                    .name(t.name())
                    .inputSchema(schemaBuilder.build());
            if (t.description() != null && !t.description().isEmpty()) tb.description(t.description());
            b.addTool(tb.build());
        }

        if (request.toolChoice() != null) {
            switch (request.toolChoice().mode()) {
                case AUTO -> b.toolChoice(ToolChoice.ofAuto(ToolChoiceAuto.builder().build()));
                case REQUIRED -> b.toolChoice(ToolChoice.ofAny(ToolChoiceAny.builder().build()));
                case NONE -> b.toolChoice(ToolChoice.ofNone(ToolChoiceNone.builder().build()));
                case SPECIFIC -> b.toolChoice(ToolChoice.ofTool(
                        ToolChoiceTool.builder().name(request.toolChoice().toolName()).build()));
            }
        }

        if (clientRequest != null) {
            String version = clientRequest.getHeader("anthropic-version");
            if (version != null && !version.isBlank()) b.putAdditionalHeader("anthropic-version", version);
            String beta = clientRequest.getHeader("anthropic-beta");
            if (beta != null && !beta.isBlank()) b.putAdditionalHeader("anthropic-beta", beta);
        }

        return b.build();
    }

    private static void addMergedMessage(MessageCreateParams.Builder b, boolean assistant,
                                         List<ContentBlockParam> blocks) {
        if (assistant) {
            b.addAssistantMessageOfContentBlockParams(blocks);
        } else {
            b.addUserMessageOfContentBlockParams(blocks);
        }
    }

    private static List<ContentBlockParam> encodeBlocks(CanonicalMessage msg) {
        List<ContentBlockParam> blocks = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            switch (part) {
                case ContentPart.TextPart t -> {
                    if (!t.text().isEmpty() || msg.parts().size() == 1) {
                        blocks.add(ContentBlockParam.ofText(TextBlockParam.builder().text(t.text()).build()));
                    }
                }
                case ContentPart.ReasoningPart ignored -> {
                    // 不回传无签名的历史推理文本
                }
                case ContentPart.ImagePart img -> {
                    if (img.base64Data() != null && !img.base64Data().isEmpty()) {
                        Base64ImageSource.MediaType mediaType = Base64ImageSource.MediaType.of(
                                img.mimeType() != null && !img.mimeType().isEmpty() ? img.mimeType() : "image/png");
                        blocks.add(ContentBlockParam.ofImage(ImageBlockParam.builder()
                                .source(Base64ImageSource.builder()
                                        .mediaType(mediaType)
                                        .data(img.base64Data())
                                        .build())
                                .build()));
                    } else if (img.url() != null && !img.url().isEmpty()) {
                        blocks.add(ContentBlockParam.ofImage(ImageBlockParam.builder()
                                .source(UrlImageSource.builder().url(img.url()).build())
                                .build()));
                    }
                }
                case ContentPart.ToolCallPart tc -> {
                    ToolUseBlockParam.Input.Builder inputBuilder = ToolUseBlockParam.Input.builder();
                    JsonNode args = tc.arguments();
                    if (args != null && args.isObject()) {
                        for (Map.Entry<String, JsonNode> e : args.properties()) {
                            inputBuilder.putAdditionalProperty(
                                    e.getKey(), JsonValue.fromJsonNode(SdkJsonBridge.toJackson2(e.getValue())));
                        }
                    } else if (args != null && !args.isNull()) {
                        inputBuilder.putAdditionalProperty("value", JsonValue.fromJsonNode(SdkJsonBridge.toJackson2(args)));
                    }
                    blocks.add(ContentBlockParam.ofToolUse(ToolUseBlockParam.builder()
                            .id(tc.id() != null && !tc.id().isEmpty() ? tc.id() : "toolu_" + shortId())
                            .name(tc.name())
                            .input(inputBuilder.build())
                            .build()));
                }
                case ContentPart.ToolResultPart tr -> {
                    ToolResultBlockParam.Builder trb = ToolResultBlockParam.builder()
                            .toolUseId(tr.toolCallId() != null ? tr.toolCallId() : "")
                            .content(tr.content());
                    if (tr.isError()) trb.isError(true);
                    blocks.add(ContentBlockParam.ofToolResult(trb.build()));
                }
            }
        }
        return blocks;
    }

    private static CanonicalResponse decodeResponse(Message msg, String externalModel) {
        String id = !msg.id().isBlank() ? msg.id() : "msg_" + shortId();
        List<ContentPart> parts = new ArrayList<>();
        boolean hasTools = false;
        for (ContentBlock block : msg.content()) {
            if (block.isThinking()) {
                String thinking = block.asThinking().thinking();
                if (!thinking.isEmpty()) parts.add(new ContentPart.ReasoningPart(thinking));
            } else if (block.isText()) {
                String text = block.asText().text();
                if (!text.isEmpty()) parts.add(new ContentPart.TextPart(text));
            } else if (block.isToolUse()) {
                hasTools = true;
                ToolUseBlock tu = block.asToolUse();
                String tcId = !tu.id().isBlank() ? tu.id() : "toolu_" + shortId();
                JsonNode args = SdkJsonBridge.parseObjectOrWrap(tu._input().toString());
                parts.add(new ContentPart.ToolCallPart(tcId, tu.name(), args));
            }
        }
        Usage u = msg.usage();
        CanonicalUsage usage = new CanonicalUsage(
                u.inputTokens(),
                u.outputTokens(),
                u.cacheReadInputTokens().orElse(0L),
                u.cacheCreationInputTokens().orElse(0L),
                0L);
        String stop = msg.stopReason().map(Object::toString).orElse("");
        return new CanonicalResponse(id, externalModel, parts, mapStopReason(stop, hasTools), usage);
    }

    private static StopReason mapStopReason(String reason, boolean hasTools) {
        if (hasTools && ("tool_use".equals(reason) || reason == null || reason.isEmpty())) {
            return StopReason.TOOL_CALLS;
        }
        return switch (reason == null ? "" : reason) {
            case "max_tokens" -> StopReason.LENGTH;
            case "tool_use" -> StopReason.TOOL_CALLS;
            case "end_turn", "stop_sequence", "" -> StopReason.STOP;
            default -> StopReason.OTHER;
        };
    }

    private static SdkInvocationException toServiceException(AnthropicServiceException e) {
        String retryHeader = e.headers().values("retry-after").stream().findFirst().orElse(null);
        Duration retryAfter = RetryAfter.parse(retryHeader, Instant.now());
        String body = e.body().toString();
        return SdkInvocationException.httpStatus(e.statusCode(), body, retryAfter, e);
    }

    private static SdkInvocationException translateRuntime(RuntimeException e) {
        if (e.getCause() instanceof AnthropicServiceException se) return toServiceException(se);
        return SdkInvocationException.fromNetworkError(e);
    }

    private static String shortId() {
        return SdkJsonBridge.shortId();
    }

    /** 将配置好 HTTPS/SOCKS5 代理的 OkHttpClient 适配为 Anthropic 官方 SDK 的 {@link HttpClient}。 */
    private record OkHttpAnthropicHttpClient(OkHttpClient delegate) implements HttpClient {

        @Override
        public @NotNull HttpResponse execute(@NotNull HttpRequest request, @NotNull RequestOptions requestOptions) {
            OkHttpClient effective = delegate;
            if (requestOptions.timeout().isPresent()) {
                Timeout t = requestOptions.timeout().get();
                effective = delegate.newBuilder()
                        .connectTimeout(t.connect())
                        .readTimeout(t.read())
                        .writeTimeout(t.write())
                        .callTimeout(t.request())
                        .build();
            }
            Request okReq = toOkHttpRequest(request);
            try {
                Response res = effective.newCall(okReq).execute();
                return toAnthropicResponse(res);
            } catch (IOException e) {
                throw new AnthropicIoException("Request failed", e);
            }
        }

        @Override
        public @NotNull CompletableFuture<HttpResponse> executeAsync(
                @NotNull HttpRequest request, @NotNull RequestOptions requestOptions) {
            return CompletableFuture.supplyAsync(() -> execute(request, requestOptions));
        }

        @Override
        public void close() {
            ProxySupport.closeQuietly(delegate);
        }

        private static Request toOkHttpRequest(HttpRequest req) {
            Request.Builder b = new Request.Builder().url(req.url());
            Headers headers = req.headers();
            for (String name : headers.names()) {
                for (String value : headers.values(name)) {
                    b.addHeader(name, value);
                }
            }
            HttpMethod method = req.method();
            RequestBody body = null;
            if (req.body().isPresent()) {
                HttpRequestBody sdkBody = req.body().get();
                String contentType = sdkBody.contentType();
                MediaType mediaType = contentType != null ? MediaType.parse(contentType) : null;
                body = new RequestBody() {
                    @Override
                    public MediaType contentType() {
                        return mediaType;
                    }

                    @Override
                    public long contentLength() {
                        return sdkBody.contentLength();
                    }

                    @Override
                    public void writeTo(@NotNull BufferedSink sink) {
                        sdkBody.writeTo(sink.outputStream());
                    }
                };
            } else if (method == HttpMethod.POST || method == HttpMethod.PUT || method == HttpMethod.PATCH) {
                body = RequestBody.create(new byte[0]);
            }
            b.method(method.name(), body);
            return b.build();
        }

        private static HttpResponse toAnthropicResponse(Response res) {
            Headers.Builder hb = Headers.builder();
            for (Map.Entry<String, List<String>> entry : res.headers().toMultimap().entrySet()) {
                hb.put(entry.getKey(), entry.getValue());
            }
            Headers anthropicHeaders = hb.build();
            ResponseBody resBody = res.body();
            InputStream stream = resBody != null ? resBody.byteStream() : InputStream.nullInputStream();
            return new HttpResponse() {
                @Override
                public int statusCode() {
                    return res.code();
                }

                @Override
                public @NotNull Headers headers() {
                    return anthropicHeaders;
                }

                @Override
                public @NotNull InputStream body() {
                    return stream;
                }

                @Override
                public void close() {
                    res.close();
                }
            };
        }
    }
}
