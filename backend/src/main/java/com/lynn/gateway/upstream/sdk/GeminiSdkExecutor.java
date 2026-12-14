package com.lynn.gateway.upstream.sdk;

import com.google.genai.Client;
import com.google.genai.Pager;
import com.google.genai.ResponseStream;
import com.google.genai.errors.ApiException;
import com.google.genai.types.Candidate;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionCallingConfig;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import com.google.genai.types.ListModelsConfig;
import com.google.genai.types.Model;
import com.google.genai.types.Part;
import com.google.genai.types.Tool;
import com.google.genai.types.ToolConfig;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import okhttp3.OkHttpClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Google Gemini 官方 Java SDK（{@code com.google.genai:google-genai}）执行器。
 *
 * <ul>
 *   <li>通过 {@link Client#models} 调用原生 {@code generateContent}、{@code generateContentStream} 与 {@code list}</li>
 *   <li>默认使用 {@code v1beta} 与 {@code x-goog-api-key} 鉴权头，支持自定义 {@code baseUrl}（含反代/本地 mock）</li>
 *   <li>SDK 内置重试设为 1 次（不重复重试），由网关熔断器与容灾链路统一接管</li>
 * </ul>
 */
@Component
public class GeminiSdkExecutor implements VendorSdkExecutor {
    private static final String MODELS_PREFIX = "models/";

    private final UpstreamProperties properties;
    private final SdkClientCache<Client> clientCache = new SdkClientCache<>();

    public GeminiSdkExecutor(UpstreamProperties properties) {
        this.properties = properties;
    }

    @Override
    public Protocol protocol() {
        return Protocol.GEMINI;
    }

    /** 归一化 Gemini SDK baseUrl：去掉末尾误贴的 /v1beta 或 /v1，由 SDK 的 apiVersion("v1beta") 统一拼接。 */
    public static String normalizeBaseUrl(String baseUrl) {
        return UpstreamUrls.stripGeminiVersionSuffix(baseUrl);
    }

    @Override
    public CanonicalResponse complete(Channel channel, CanonicalRequest request, HttpServletRequest clientRequest)
            throws SdkInvocationException {
        Client client = clientFor(channel, properties.nonStreamResponseTimeout());
        List<Content> contents = buildContents(request);
        GenerateContentConfig config = buildConfig(request);
        String model = stripModelsPrefix(request.model());

        try {
            GenerateContentResponse response = client.models.generateContent(model, contents, config);
            return decodeResponse(response, request.model());
        } catch (ApiException e) {
            throw SdkInvocationException.httpStatus(e.code(), formatApiException(e), null, e);
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    @Override
    public void stream(Channel channel, CanonicalRequest request, HttpServletRequest clientRequest,
                       SdkStreamCallback callback) throws SdkInvocationException, IOException {
        Client client = clientFor(channel, properties.streamResponseTimeout());
        List<Content> contents = buildContents(request);
        GenerateContentConfig config = buildConfig(request);
        String model = stripModelsPrefix(request.model());

        boolean started = false;
        boolean finished = false;
        boolean sawToolCalls = false;
        int toolIndex = 0;

        try (ResponseStream<GenerateContentResponse> stream = client.models.generateContentStream(model, contents, config)) {
            for (GenerateContentResponse chunk : stream) {
                if (!started) {
                    String id = chunk.responseId().filter(s -> !s.isBlank()).orElse("gemini-" + shortId());
                    callback.onEvent(new CanonicalStreamEvent.MessageStart(id, request.model()));
                    started = true;
                }

                String finishReason = "";
                List<Candidate> candidates = chunk.candidates().orElse(List.of());
                if (!candidates.isEmpty()) {
                    Candidate c = candidates.getFirst();
                    List<Part> parts = c.content().flatMap(Content::parts).orElse(List.of());
                    for (Part p : parts) {
                        boolean isThought = p.thought().orElse(false);
                        if (isThought && p.text().isPresent() && !p.text().get().isEmpty()) {
                            callback.onEvent(new CanonicalStreamEvent.ReasoningDelta(p.text().get()));
                        } else if (!isThought && p.text().isPresent() && !p.text().get().isEmpty()) {
                            callback.onEvent(new CanonicalStreamEvent.TextDelta(p.text().get()));
                        } else if (p.functionCall().isPresent()) {
                            sawToolCalls = true;
                            FunctionCall fc = p.functionCall().get();
                            String callId = fc.id().filter(s -> !s.isBlank()).orElse("call_" + shortId());
                            String name = fc.name().orElse("");
                            JsonNode args = SdkJsonBridge.fromObject(fc.args().orElse(Map.of()));
                            callback.onEvent(new CanonicalStreamEvent.ToolCallComplete(toolIndex++, callId, name, args));
                        }
                    }
                    finishReason = c.finishReason().map(Object::toString).orElse("");
                }

                if (chunk.usageMetadata().isPresent()) {
                    callback.onEvent(new CanonicalStreamEvent.UsageDelta(decodeUsage(chunk.usageMetadata().get())));
                }

                if (!finishReason.isEmpty() && !"FINISH_REASON_UNSPECIFIED".equals(finishReason) && !finished) {
                    finished = true;
                    callback.onEvent(new CanonicalStreamEvent.MessageEnd(mapFinishReason(finishReason, sawToolCalls)));
                }
            }
            if (!finished) {
                callback.onEvent(new CanonicalStreamEvent.MessageEnd(sawToolCalls ? StopReason.TOOL_CALLS : StopReason.STOP));
            }
        } catch (ApiException e) {
            throw SdkInvocationException.httpStatus(e.code(), formatApiException(e), null, e);
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    @Override
    public List<String> listModels(Channel channel) throws SdkInvocationException {
        Client client = clientFor(channel, properties.streamResponseTimeout());
        try {
            Pager<Model> pager = client.models.list(ListModelsConfig.builder().build());
            List<String> ids = new ArrayList<>();
            List<String> allIds = new ArrayList<>();
            for (Model m : pager) {
                String stripped = m.name().filter(s -> !s.isBlank()).map(GeminiSdkExecutor::stripModelsPrefix).orElse("");
                if (stripped.isEmpty()) continue;
                allIds.add(stripped);
                List<String> actions = m.supportedActions().orElse(List.of());
                if (!actions.isEmpty() && !actions.contains("generateContent") && !actions.contains("embedContent")) continue;
                ids.add(stripped);
            }
            return ids.isEmpty() ? allIds : ids;
        } catch (ApiException e) {
            throw SdkInvocationException.httpStatus(e.code(), formatApiException(e), null, e);
        } catch (RuntimeException e) {
            throw translateRuntime(e);
        }
    }

    @Override
    public void close() {
        clientCache.close();
    }

    private Client clientFor(Channel channel, Duration timeout) {
        String baseUrl = normalizeBaseUrl(channel.baseUrl());
        return clientCache.get(channel, baseUrl, timeout, this::createGeminiClient);
    }

    private SdkClientCache.ManagedClient<Client> createGeminiClient(
            String baseUrl, String apiKey, ProxyConfig proxy, long readTimeoutMs) {
        int timeoutMs = (int) Math.min(Integer.MAX_VALUE, readTimeoutMs);
        Client.Builder builder = Client.builder()
                .apiKey(apiKey)
                .httpOptions(HttpOptions.builder()
                        .baseUrl(baseUrl)
                        .apiVersion("v1beta")
                        .timeout(timeoutMs)
                        .retryOptions(HttpRetryOptions.builder().attempts(1).build())
                        .build());
        OkHttpClient customHttp = null;
        if (proxy != null) {
            customHttp = ProxySupport.newOkHttpClient(
                    proxy,
                    properties.connectTimeout(),
                    Duration.ofMillis(timeoutMs),
                    Duration.ofSeconds(30),
                    false);
            builder.clientOptions(ClientOptions.builder()
                    .customHttpClient(customHttp)
                    .build());
        }
        Client client = builder.build();
        // 显式一并托管自定义代理 OkHttpClient，淘汰或停机时释放连接池与后台线程池
        return SdkClientCache.ManagedClient.of(client, client, customHttp);
    }

    private static List<Content> buildContents(CanonicalRequest request) {
        Map<String, String> toolCallNames = request.toolCallNames();
        List<Content> result = new ArrayList<>();
        String pendingRole = null;
        List<Part> pendingParts = new ArrayList<>();

        for (CanonicalMessage msg : request.messages()) {
            if (msg.role() == CanonicalMessage.Role.SYSTEM) continue;
            String geminiRole = msg.role() == CanonicalMessage.Role.ASSISTANT ? "model" : "user";
            List<Part> encoded = encodeParts(msg, toolCallNames);
            if (encoded.isEmpty()) continue;

            if (geminiRole.equals(pendingRole)) {
                pendingParts.addAll(encoded);
            } else {
                if (pendingRole != null && !pendingParts.isEmpty()) {
                    result.add(Content.builder().role(pendingRole).parts(List.copyOf(pendingParts)).build());
                }
                pendingRole = geminiRole;
                pendingParts = new ArrayList<>(encoded);
            }
        }
        if (pendingRole != null && !pendingParts.isEmpty()) {
            result.add(Content.builder().role(pendingRole).parts(List.copyOf(pendingParts)).build());
        }
        if (result.isEmpty()) {
            result.add(Content.builder().role("user").parts(List.of(Part.fromText(""))).build());
        }
        return result;
    }

    private static List<Part> encodeParts(CanonicalMessage msg, Map<String, String> toolCallNames) {
        List<Part> parts = new ArrayList<>();
        for (ContentPart part : msg.parts()) {
            switch (part) {
                case ContentPart.TextPart t -> {
                    if (!t.text().isEmpty() || msg.parts().size() == 1) {
                        parts.add(Part.fromText(t.text()));
                    }
                }
                case ContentPart.ReasoningPart ignored -> {
                    // 历史思考内容不作为普通文本回灌 Gemini
                }
                case ContentPart.ImagePart img -> {
                    if (img.base64Data() != null && !img.base64Data().isEmpty()) {
                        String mime = img.mimeType() != null && !img.mimeType().isEmpty() ? img.mimeType() : "image/png";
                        parts.add(Part.fromBytes(Base64.getDecoder().decode(img.base64Data()), mime));
                    } else if (img.url() != null && !img.url().isEmpty()) {
                        String mime = img.mimeType() != null && !img.mimeType().isEmpty() ? img.mimeType() : "image/jpeg";
                        parts.add(Part.fromUri(img.url(), mime));
                    }
                }
                case ContentPart.ToolCallPart tc -> {
                    Map<String, Object> args = SdkJsonBridge.toMap(tc.arguments());
                    parts.add(Part.fromFunctionCall(tc.name(), args));
                }
                case ContentPart.ToolResultPart tr -> {
                    String fnName = tr.name();
                    if ((fnName == null || fnName.isEmpty()) && tr.toolCallId() != null) {
                        fnName = toolCallNames.get(tr.toolCallId());
                    }
                    if (fnName == null || fnName.isEmpty()) {
                        fnName = tr.toolCallId() != null && !tr.toolCallId().isEmpty() ? tr.toolCallId() : "tool";
                    }
                    Map<String, Object> responseMap = buildFunctionResponseMap(tr.content(), tr.isError());
                    parts.add(Part.fromFunctionResponse(fnName, responseMap));
                }
            }
        }
        return parts;
    }

    private static Map<String, Object> buildFunctionResponseMap(String content, boolean isError) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (isError) {
            map.put("error", content);
            return map;
        }
        if (content != null && content.trim().startsWith("{")) {
            JsonNode parsed = SdkJsonBridge.parseObjectOrWrap(content);
            if (!parsed.has("_raw")) {
                Map<String, Object> objMap = SdkJsonBridge.toMap(parsed);
                if (!objMap.isEmpty()) return objMap;
            }
        }
        map.put("result", content == null ? "" : content);
        return map;
    }

    private static GenerateContentConfig buildConfig(CanonicalRequest request) {
        GenerateContentConfig.Builder cfg = GenerateContentConfig.builder();
        String sys = request.joinedSystemText();
        if (!sys.isEmpty()) {
            cfg.systemInstruction(Content.builder().parts(List.of(Part.fromText(sys))).build());
        }
        if (request.temperature() != null) cfg.temperature(request.temperature().floatValue());
        if (request.topP() != null) cfg.topP(request.topP().floatValue());
        if (request.maxTokens() != null) cfg.maxOutputTokens(request.maxTokens());
        if (!request.stopSequences().isEmpty()) cfg.stopSequences(request.stopSequences());

        if (!request.tools().isEmpty()) {
            List<FunctionDeclaration> decls = new ArrayList<>();
            for (CanonicalTool t : request.tools()) {
                FunctionDeclaration.Builder fd = FunctionDeclaration.builder().name(t.name());
                if (t.description() != null && !t.description().isEmpty()) fd.description(t.description());
                if (t.parametersSchema() != null && t.parametersSchema().isObject()) {
                    fd.parametersJsonSchema(SdkJsonBridge.sanitizeGeminiSchemaMap(t.parametersSchema()));
                }
                decls.add(fd.build());
            }
            cfg.tools(List.of(Tool.builder().functionDeclarations(decls).build()));
        }

        if (request.toolChoice() != null) {
            FunctionCallingConfig.Builder fcc = FunctionCallingConfig.builder();
            switch (request.toolChoice().mode()) {
                case AUTO -> fcc.mode("AUTO");
                case NONE -> fcc.mode("NONE");
                case REQUIRED -> fcc.mode("ANY");
                case SPECIFIC -> {
                    fcc.mode("ANY");
                    if (request.toolChoice().toolName() != null && !request.toolChoice().toolName().isEmpty()) {
                        fcc.allowedFunctionNames(List.of(request.toolChoice().toolName()));
                    }
                }
            }
            cfg.toolConfig(ToolConfig.builder().functionCallingConfig(fcc.build()).build());
        }
        return cfg.build();
    }

    private static CanonicalResponse decodeResponse(GenerateContentResponse response, String externalModel) {
        String id = response.responseId().filter(s -> !s.isBlank()).orElse("gemini-" + shortId());
        List<ContentPart> parts = new ArrayList<>();
        boolean hasToolCalls = false;
        String finishReason = "";

        List<Candidate> candidates = response.candidates().orElse(List.of());
        if (!candidates.isEmpty()) {
            Candidate c = candidates.getFirst();
            finishReason = c.finishReason().map(Object::toString).orElse("");
            for (Part p : c.content().flatMap(Content::parts).orElse(List.of())) {
                boolean isThought = p.thought().orElse(false);
                if (isThought && p.text().isPresent() && !p.text().get().isEmpty()) {
                    parts.add(new ContentPart.ReasoningPart(p.text().get()));
                } else if (!isThought && p.text().isPresent() && !p.text().get().isEmpty()) {
                    parts.add(new ContentPart.TextPart(p.text().get()));
                } else if (p.functionCall().isPresent()) {
                    hasToolCalls = true;
                    FunctionCall fc = p.functionCall().get();
                    String callId = fc.id().filter(s -> !s.isBlank()).orElse("call_" + shortId());
                    String name = fc.name().orElse("");
                    JsonNode args = SdkJsonBridge.fromObject(fc.args().orElse(Map.of()));
                    parts.add(new ContentPart.ToolCallPart(callId, name, args));
                }
            }
        }

        CanonicalUsage usage = response.usageMetadata().map(GeminiSdkExecutor::decodeUsage).orElse(CanonicalUsage.EMPTY);
        return new CanonicalResponse(id, externalModel, parts, mapFinishReason(finishReason, hasToolCalls), usage);
    }

    private static CanonicalUsage decodeUsage(GenerateContentResponseUsageMetadata u) {
        long prompt = u.promptTokenCount().orElse(0);
        long cached = Math.max(0, u.cachedContentTokenCount().orElse(0));
        long input = Math.max(0, prompt - cached);
        long candidates = Math.max(0, u.candidatesTokenCount().orElse(0));
        long thoughts = Math.max(0, u.thoughtsTokenCount().orElse(0));
        return new CanonicalUsage(input, candidates + thoughts, cached, 0, thoughts);
    }

    private static StopReason mapFinishReason(String reason, boolean hasToolCalls) {
        if (hasToolCalls) return StopReason.TOOL_CALLS;
        return switch (reason == null ? "" : reason) {
            case "STOP", "FINISH_REASON_UNSPECIFIED", "" -> StopReason.STOP;
            case "MAX_TOKENS" -> StopReason.LENGTH;
            case "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII" -> StopReason.CONTENT_FILTER;
            default -> StopReason.OTHER;
        };
    }

    private static String stripModelsPrefix(String name) {
        if (name == null) return "";
        String trimmed = name.trim();
        return trimmed.startsWith(MODELS_PREFIX) ? trimmed.substring(MODELS_PREFIX.length()) : trimmed;
    }

    private static String formatApiException(ApiException e) {
        String status = e.status();
        String msg = e.message();
        if (status != null && !status.isBlank() && msg != null && !msg.isBlank()) {
            return "[" + status + "] " + msg;
        }
        return msg != null && !msg.isBlank() ? msg : e.toString();
    }

    private static SdkInvocationException translateRuntime(RuntimeException e) {
        if (e.getCause() instanceof ApiException apiEx) {
            return SdkInvocationException.httpStatus(apiEx.code(), formatApiException(apiEx), null, apiEx);
        }
        return SdkInvocationException.fromNetworkError(e);
    }

    private static String shortId() {
        return SdkJsonBridge.shortId();
    }
}
