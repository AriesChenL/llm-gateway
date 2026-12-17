package com.lynn.gateway.relay;

import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.observability.ResponsePreviewCapture;
import com.lynn.gateway.observability.TraceProperties;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.protocol.embedding.EmbeddingAdapter;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.CanonicalUsage;
import com.lynn.gateway.protocol.ir.StreamEncoder;
import com.lynn.gateway.upstream.UpstreamResponse;
import com.lynn.gateway.upstream.sdk.SdkInvocationException;
import com.lynn.gateway.upstream.sdk.VendorSdkExecutor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 把上游响应转给调用方，顺带读取用量：
 * <ul>
 *   <li>入口与上游协议一致时，保持零损耗原样透传</li>
 *   <li>跨协议或官方 SDK 路径时，将统一 IR 响应/实时流事件编码回入口协议格式</li>
 * </ul>
 * 读上游出错抛 {@link UpstreamStreamException}，写调用方出错抛 {@link ClientDisconnectedException}，
 * 方便熔断器区分是谁的问题。
 */
@Component
public class ResponseStreamer {
    private static final int ERROR_SNIPPET = 2048;

    private final JsonMapper json;
    private final TraceProperties traceProperties;

    @org.springframework.beans.factory.annotation.Autowired
    public ResponseStreamer(JsonMapper json, TraceProperties traceProperties) {
        this.json = json;
        this.traceProperties = traceProperties == null ? TraceProperties.defaults() : traceProperties;
    }

    public ResponseStreamer(JsonMapper json) {
        this(json, TraceProperties.defaults());
    }

    /** 同协议直通转发成功的响应（流式或非流式）。 */
    public void relay(RelayContext ctx, ProtocolAdapter upstreamProtocol, UpstreamResponse upstream) throws IOException {
        relay(ctx, upstreamProtocol, upstream, ctx.model(), null, false, null);
    }

    /**
     * 同协议直通转发成功的响应（流式或非流式）；当开启内容质量检测且后续仍有降级候选时，
     * 在响应头与上下文提交前检测空响应与模型拒答，命中则抛出 {@link ResponseFallbackTriggeredException}。
     */
    public void relay(RelayContext ctx, ProtocolAdapter upstreamProtocol, UpstreamResponse upstream,
                      String candidateModel, FallbackPolicy.FallbackTriggers triggers,
                      boolean allowContentFallback, Runnable onBeforeCommit) throws IOException {
        boolean inspect = allowContentFallback && triggers != null && triggers.needsResponseInspection();
        try (InputStream in = upstream.body()) {
            if (!ctx.stream()) {
                byte[] body = readAll(in);
                if (inspect) {
                    ResponseQualityInspector.InspectionResult result = ResponseQualityInspector.inspectRawJson(
                            body, upstreamProtocol, candidateModel, triggers, json);
                    if (result.rejected()) {
                        throw new ResponseFallbackTriggeredException(result.fallbackReasonCode(), result.detail());
                    }
                }
                if (onBeforeCommit != null) onBeforeCommit.run();
                commitPassthroughHeaders(ctx.response(), upstream);
                ctx.responsePreview(ResponsePreviewCapture.fromRawJson(
                        body, upstreamProtocol, candidateModel, traceProperties, json));
                writeBody(ctx.response().getOutputStream(), readUsage(ctx, upstreamProtocol, body));
                return;
            }

            if (!inspect) {
                if (onBeforeCommit != null) onBeforeCommit.run();
                commitPassthroughHeaders(ctx.response(), upstream);
                streamPassthroughEvents(ctx, upstreamProtocol, in, ctx.response().getOutputStream());
                return;
            }

            streamPassthroughWithGate(ctx, upstreamProtocol, upstream, in, triggers, onBeforeCommit);
        }
    }

    private static void commitPassthroughHeaders(HttpServletResponse res, UpstreamResponse upstream) {
        res.setStatus(upstream.status());
        String contentType = upstream.header("content-type");
        res.setContentType(contentType != null ? contentType : "application/json");
    }

    /** 同协议 SSE 门控转发：在确认非空且未命中拒答前先缓冲帧，一旦通过门控立刻切换为实时逐行透传。 */
    private void streamPassthroughWithGate(RelayContext ctx, ProtocolAdapter upstreamProtocol,
                                           UpstreamResponse upstream, InputStream in,
                                           FallbackPolicy.FallbackTriggers triggers,
                                           Runnable onBeforeCommit) throws IOException {
        ResponseQualityInspector.StreamQualityGate gate = new ResponseQualityInspector.StreamQualityGate(triggers);
        ResponsePreviewCapture.StreamCollector previewCollector =
                ResponsePreviewCapture.newStreamCollector(traceProperties, json);
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        List<String> bufferedLines = new ArrayList<>();
        List<String> bufferedUsageJson = new ArrayList<>();
        OutputStream out = null;

        String line;
        while ((line = readLine(reader)) != null) {
            if (!gate.released()) {
                bufferedLines.add(line);
                if (line.startsWith("data:")) {
                    String data = line.substring(5).trim();
                    if (!data.isEmpty() && !"[DONE]".equals(data)) {
                        previewCollector.onRawSseData(data);
                        if (data.contains("\"usage")) {
                            bufferedUsageJson.add(data);
                        }
                        try {
                            JsonNode node = json.readTree(data);
                            gate.onSignal(ResponseQualityInspector.inspectRawStreamEvent(node));
                        } catch (JacksonException ignored) {
                            // 非 JSON 注释或心跳帧忽略
                        }
                    }
                }
                if (gate.released()) {
                    if (onBeforeCommit != null) onBeforeCommit.run();
                    commitPassthroughHeaders(ctx.response(), upstream);
                    for (String usageJson : bufferedUsageJson) {
                        readUsage(ctx, upstreamProtocol, usageJson);
                    }
                    bufferedUsageJson.clear();
                    out = ctx.response().getOutputStream();
                    flushBufferedPassthroughLines(ctx, out, bufferedLines);
                    bufferedLines.clear();
                }
                continue;
            }

            if (!line.isEmpty()) ctx.firstByte();
            if (line.startsWith("data:")) {
                String data = line.substring(5).trim();
                if (!data.isEmpty() && !"[DONE]".equals(data)) {
                    previewCollector.onRawSseData(data);
                    if (data.contains("\"usage")) {
                        readUsage(ctx, upstreamProtocol, data);
                    }
                }
            }
            write(out, (line + "\n").getBytes(StandardCharsets.UTF_8), line.isEmpty());
        }

        if (!gate.released()) {
            gate.onStreamEnd();
            if (onBeforeCommit != null) onBeforeCommit.run();
            commitPassthroughHeaders(ctx.response(), upstream);
            for (String usageJson : bufferedUsageJson) {
                readUsage(ctx, upstreamProtocol, usageJson);
            }
            out = ctx.response().getOutputStream();
            flushBufferedPassthroughLines(ctx, out, bufferedLines);
        }
        ctx.responsePreview(previewCollector.finish());
        if (out != null) {
            write(out, new byte[0], true);
        }
    }

    private static void flushBufferedPassthroughLines(RelayContext ctx, OutputStream out, List<String> lines)
            throws ClientDisconnectedException {
        for (String buffered : lines) {
            if (!buffered.isEmpty()) ctx.firstByte();
            write(out, (buffered + "\n").getBytes(StandardCharsets.UTF_8), buffered.isEmpty());
        }
    }

    /** 将官方 SDK 返回的统一非流式响应编码为入口协议 JSON 并返回。 */
    public void writeCanonicalResponse(RelayContext ctx, CanonicalResponse canonical) throws IOException {
        canonical.usage().applyTo(ctx.usage());
        ctx.responsePreview(ResponsePreviewCapture.fromCanonical(canonical, traceProperties, json));
        ObjectNode encoded = ctx.protocol().encodeResponse(canonical);
        HttpServletResponse res = ctx.response();
        res.setStatus(200);
        res.setContentType("application/json");
        writeBody(res.getOutputStream(), json.writeValueAsBytes(encoded));
    }

    /**
     * 通过厂商官方 SDK 发起流式调用，并把逐帧统一流事件实时编码为入口协议 SSE 输出。
     *
     * <p>响应头延迟到第一帧事件到达时才提交：若官方 SDK 在首字节前抛出 401/429/5xx 等错误，
     * 会保留 {@link SdkInvocationException} 供 {@code ForwardFilter} 熔断并无缝切换至下一渠道；
     * 首字节已发出后若流中断，则包装为 {@link UpstreamStreamException} 记录流故障。
     */
    public void streamFromSdk(RelayContext ctx, VendorSdkExecutor sdk, Channel channel, CanonicalRequest request,
                              String externalModel, String fallbackHeaderModel)
            throws SdkInvocationException, IOException {
        streamFromSdk(ctx, sdk, channel, request, externalModel, fallbackHeaderModel, null, false);
    }

    /**
     * 通过厂商官方 SDK 发起流式调用并支持可选的首段内容质量门控（空响应/拒答降级）。
     * 当门控拒绝时，响应头尚未提交且不会污染 {@code ctx.usage()}。
     */
    public void streamFromSdk(RelayContext ctx, VendorSdkExecutor sdk, Channel channel, CanonicalRequest request,
                              String externalModel, String fallbackHeaderModel,
                              FallbackPolicy.FallbackTriggers triggers, boolean allowContentFallback)
            throws SdkInvocationException, IOException {
        streamFromSdk(ctx, sdk, channel, request, externalModel, fallbackHeaderModel, triggers, allowContentFallback,
                ctx.request());
    }

    public void streamFromSdk(RelayContext ctx, VendorSdkExecutor sdk, Channel channel, CanonicalRequest request,
                              String externalModel, String fallbackHeaderModel,
                              FallbackPolicy.FallbackTriggers triggers, boolean allowContentFallback,
                              HttpServletRequest upstreamClientRequest)
            throws SdkInvocationException, IOException {
        HttpServletResponse res = ctx.response();
        HttpServletRequest clientReq = upstreamClientRequest != null ? upstreamClientRequest : ctx.request();
        StreamEncoder encoder = ctx.protocol().newStreamEncoder(externalModel);
        AtomicBoolean headersCommitted = new AtomicBoolean(false);
        boolean inspect = allowContentFallback && triggers != null && triggers.needsResponseInspection();
        ResponsePreviewCapture.StreamCollector previewCollector =
                ResponsePreviewCapture.newStreamCollector(traceProperties, json);

        if (!inspect) {
            try {
                sdk.stream(channel, request, clientReq, event -> {
                    previewCollector.onCanonicalEvent(event);
                    if (event instanceof CanonicalStreamEvent.UsageDelta(var usage)) {
                        usage.applyTo(ctx.usage());
                    }
                    List<String> frames = encoder.encode(event);
                    writeSseFrames(ctx, res, headersCommitted, frames, fallbackHeaderModel);
                });
                writeSseFrames(ctx, res, headersCommitted, encoder.finish(), fallbackHeaderModel);
                ctx.responsePreview(previewCollector.finish());
            } catch (SdkInvocationException e) {
                if (headersCommitted.get()) {
                    ctx.responsePreview(previewCollector.finish());
                    throw new UpstreamStreamException(new IOException(e));
                }
                throw e;
            }
            return;
        }

        ResponseQualityInspector.StreamQualityGate gate = new ResponseQualityInspector.StreamQualityGate(triggers);
        List<String> bufferedFrames = new ArrayList<>();
        List<CanonicalUsage> bufferedUsages = new ArrayList<>();
        AtomicReference<ResponseFallbackTriggeredException> triggeredRef = new AtomicReference<>();

        try {
            sdk.stream(channel, request, clientReq, event -> {
                previewCollector.onCanonicalEvent(event);
                if (!gate.released()) {
                    if (event instanceof CanonicalStreamEvent.UsageDelta(var usage)) {
                        bufferedUsages.add(usage);
                    }
                    try {
                        gate.onCanonicalEvent(event);
                    } catch (ResponseFallbackTriggeredException ex) {
                        triggeredRef.set(ex);
                        throw ex;
                    }
                    List<String> frames = encoder.encode(event);
                    if (frames != null) bufferedFrames.addAll(frames);
                    if (gate.released()) {
                        for (CanonicalUsage u : bufferedUsages) u.applyTo(ctx.usage());
                        bufferedUsages.clear();
                        writeSseFrames(ctx, res, headersCommitted, bufferedFrames, fallbackHeaderModel);
                        bufferedFrames.clear();
                    }
                    return;
                }

                if (event instanceof CanonicalStreamEvent.UsageDelta(var usage)) {
                    usage.applyTo(ctx.usage());
                }
                List<String> frames = encoder.encode(event);
                writeSseFrames(ctx, res, headersCommitted, frames, fallbackHeaderModel);
            });

            if (!gate.released()) {
                gate.onStreamEnd();
                for (CanonicalUsage u : bufferedUsages) u.applyTo(ctx.usage());
                bufferedUsages.clear();
                List<String> finishFrames = encoder.finish();
                if (finishFrames != null) bufferedFrames.addAll(finishFrames);
                writeSseFrames(ctx, res, headersCommitted, bufferedFrames, fallbackHeaderModel);
                bufferedFrames.clear();
            } else {
                writeSseFrames(ctx, res, headersCommitted, encoder.finish(), fallbackHeaderModel);
            }
            ctx.responsePreview(previewCollector.finish());
        } catch (ResponseFallbackTriggeredException e) {
            throw e;
        } catch (SdkInvocationException e) {
            if (triggeredRef.get() != null) {
                throw triggeredRef.get();
            }
            if (headersCommitted.get()) {
                ctx.responsePreview(previewCollector.finish());
                throw new UpstreamStreamException(new IOException(e));
            }
            throw e;
        }
    }

    /** 转发向量化上游响应：读取用量并按需跨协议转换为标准 OpenAI Embeddings JSON 后写回调用方。 */
    public void writeEmbeddingResponse(RelayContext ctx, EmbeddingAdapter adapter, UpstreamResponse upstream,
                                       String externalModel) throws IOException {
        byte[] raw;
        try (InputStream in = upstream.body()) {
            raw = readAll(in);
        }
        byte[] outBytes;
        try {
            outBytes = adapter.transformResponse(raw, ctx.body(), externalModel, ctx.usage(), json);
        } catch (IOException e) {
            throw new UpstreamStreamException(e);
        }
        HttpServletResponse res = ctx.response();
        res.setStatus(upstream.status());
        String contentType = adapter.isPassthrough() ? upstream.header("content-type") : null;
        res.setContentType(contentType != null ? contentType : "application/json");
        ctx.firstByte();
        writeBody(res.getOutputStream(), outBytes);
    }

    /** 把上游的非故障 4xx 错误返回给调用方；同协议原样透传，跨协议转成入口协议错误格式。 */
    public void relayError(RelayContext ctx, ProtocolAdapter upstreamProtocol,
                           int status, String contentType, byte[] body) throws IOException {
        HttpServletResponse res = ctx.response();
        res.setStatus(status);
        ctx.failed(null, snippet(body));
        if (ctx.protocol().id().equals(upstreamProtocol.id())) {
            res.setContentType(contentType);
            writeBody(res.getOutputStream(), body);
        } else {
            res.setContentType("application/json");
            String msg = upstreamProtocol.extractErrorMessage(body);
            byte[] translated = ctx.protocol().errorBody("upstream_error", msg).getBytes(StandardCharsets.UTF_8);
            writeBody(res.getOutputStream(), translated);
        }
    }

    /** 把官方 SDK 返回的非故障 4xx 错误转成入口协议错误体返回。 */
    public void writeSdkClientError(RelayContext ctx, int status, String message) throws IOException {
        HttpServletResponse res = ctx.response();
        res.setStatus(status);
        res.setContentType("application/json");
        ctx.failed(null, message);
        byte[] translated = ctx.protocol().errorBody("upstream_error", message).getBytes(StandardCharsets.UTF_8);
        writeBody(res.getOutputStream(), translated);
    }

    /** 读完上游响应体，读失败算上游故障。 */
    public static byte[] readAll(InputStream in) throws UpstreamStreamException {
        try {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UpstreamStreamException(e);
        }
    }

    public static String snippet(byte[] body) {
        return new String(body, 0, Math.min(body.length, ERROR_SNIPPET), StandardCharsets.UTF_8);
    }

    /** 同协议 SSE：逐行转发，每个事件结束时 flush，同时低开销增量采集响应预览。 */
    private void streamPassthroughEvents(RelayContext ctx, ProtocolAdapter upstreamProtocol,
                                         InputStream in, OutputStream out) throws IOException {
        ResponsePreviewCapture.StreamCollector previewCollector =
                ResponsePreviewCapture.newStreamCollector(traceProperties, json);
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        try {
            while ((line = readLine(reader)) != null) {
                if (!line.isEmpty()) ctx.firstByte();
                if (line.startsWith("data:")) {
                    String data = line.substring(5).trim();
                    if (!data.isEmpty() && !"[DONE]".equals(data)) {
                        previewCollector.onRawSseData(data);
                        if (data.contains("\"usage")) {
                            readUsage(ctx, upstreamProtocol, data);
                        }
                    }
                }
                write(out, (line + "\n").getBytes(StandardCharsets.UTF_8), line.isEmpty());
            }
            write(out, new byte[0], true);
        } finally {
            ctx.responsePreview(previewCollector.finish());
        }
    }

    private static void writeSseFrames(RelayContext ctx, HttpServletResponse res,
                                       AtomicBoolean headersCommitted, List<String> frames,
                                       String fallbackHeaderModel)
            throws ClientDisconnectedException {
        if (frames == null || frames.isEmpty()) return;
        for (String frame : frames) {
            if (frame == null || frame.isEmpty()) continue;
            if (headersCommitted.compareAndSet(false, true)) {
                res.setStatus(200);
                res.setContentType("text/event-stream; charset=utf-8");
                res.setHeader("Cache-Control", "no-cache");
                if (fallbackHeaderModel != null) {
                    res.setHeader("x-fallback-model", fallbackHeaderModel);
                }
            }
            ctx.firstByte();
            try {
                OutputStream out = res.getOutputStream();
                out.write(frame.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException e) {
                throw new ClientDisconnectedException(e);
            }
        }
    }

    private byte[] readUsage(RelayContext ctx, ProtocolAdapter upstreamProtocol, byte[] body) {
        readUsage(ctx, upstreamProtocol, new String(body, StandardCharsets.UTF_8));
        return body;
    }

    private void readUsage(RelayContext ctx, ProtocolAdapter upstreamProtocol, String jsonText) {
        try {
            upstreamProtocol.readUsage(json.readTree(jsonText), ctx.usage());
        } catch (JacksonException ignored) {
            // 记账出错也不能影响返回给调用方的响应
        }
    }

    private static String readLine(BufferedReader reader) throws UpstreamStreamException {
        try {
            return reader.readLine();
        } catch (IOException e) {
            throw new UpstreamStreamException(e);
        }
    }

    private static void writeBody(OutputStream out, byte[] body) throws ClientDisconnectedException {
        write(out, body, true);
    }

    private static void write(OutputStream out, byte[] bytes, boolean flush) throws ClientDisconnectedException {
        try {
            out.write(bytes);
            if (flush) out.flush();
        } catch (IOException e) {
            throw new ClientDisconnectedException(e);
        }
    }
}
