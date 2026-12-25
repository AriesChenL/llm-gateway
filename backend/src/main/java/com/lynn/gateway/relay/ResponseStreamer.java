package com.lynn.gateway.relay;

import com.lynn.gateway.billing.TokenEstimator;
import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.observability.ResponsePreviewCapture;
import com.lynn.gateway.observability.TraceProperties;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.protocol.embedding.EmbeddingAdapter;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.CanonicalTool;
import com.lynn.gateway.protocol.ir.CanonicalUsage;
import com.lynn.gateway.protocol.ir.StreamDecoder;
import com.lynn.gateway.protocol.ir.StreamEncoder;
import com.lynn.gateway.upstream.UpstreamResponse;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 把上游响应转给调用方，顺带读取用量：
 * <ul>
 *   <li>入口与上游协议一致时，保持零损耗原样透传</li>
 *   <li>跨协议时，经统一 IR 解码上游响应并编码回入口协议格式</li>
 * </ul>
 * 读上游出错抛 {@link UpstreamStreamException}，写调用方出错抛 {@link ClientDisconnectedException}，
 * 方便熔断器区分是谁的问题。
 */
@Component
public class ResponseStreamer {
    private static final int ERROR_SNIPPET = 2048;
    /** 非流式响应体上限，防止异常上游把内存撑爆。 */
    private static final int MAX_RESPONSE = 64 * 1024 * 1024;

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

    /**
     * 同协议直通转发成功的响应（流式或非流式）；当开启内容质量检测且后续仍有降级候选时，
     * 在响应头与上下文提交前检测空响应与模型拒答，命中则抛出 {@link ResponseFallbackTriggeredException}。
     */
    public void relay(RelayContext ctx, ProtocolAdapter upstreamProtocol, UpstreamResponse upstream,
                      String candidateModel, FallbackPolicy.FallbackTriggers triggers,
                      boolean allowContentFallback, Runnable onBeforeCommit) throws IOException {
        boolean inspect = allowContentFallback && triggers != null && triggers.needsResponseInspection();
        try (InputStream in = upstream.body()) {
            if (ctx.stream() && isEventStream(upstream)) {
                streamPassthrough(ctx, upstreamProtocol, upstream, in,
                        inspect ? new ResponseQualityInspector.StreamQualityGate(triggers) : null, onBeforeCommit);
                return;
            }
            byte[] body = readAll(in);
            rejectErrorBody(body);
            if (inspect) {
                ResponseQualityInspector.InspectionResult result = ResponseQualityInspector.inspectRawJson(
                        body, upstreamProtocol, candidateModel, triggers, json);
                if (result.rejected()) {
                    throw new ResponseFallbackTriggeredException(result.fallbackReasonCode(), result.detail());
                }
            }
            onBeforeCommit.run();
            commitPassthroughHeaders(ctx.response(), upstream);
            ctx.responsePreview(ResponsePreviewCapture.fromRawJson(
                    body, upstreamProtocol, candidateModel, traceProperties, json));
            readUsage(ctx, upstreamProtocol, body);
            if (ctx.usage().output == 0) ctx.deliveredTokens(estimateOutput(body));
            writeBody(ctx.response().getOutputStream(), body);
        }
    }

    private static boolean isEventStream(UpstreamResponse upstream) {
        String contentType = upstream.header("content-type");
        return contentType == null || !contentType.contains("json");
    }

    /** 有些中转站出错也返回 200，正文却是错误；按渠道故障处理。 */
    private void rejectErrorBody(byte[] body) throws UpstreamStreamException {
        String error;
        try {
            error = StreamSignals.errorOf(json.readTree(body));
        } catch (JacksonException e) {
            return;
        }
        if (error != null) throw new UpstreamStreamException("upstream returned an error with HTTP 200: " + error, false);
    }

    private static void commitPassthroughHeaders(HttpServletResponse res, UpstreamResponse upstream) {
        res.setStatus(upstream.status());
        String contentType = upstream.header("content-type");
        res.setContentType(contentType != null ? contentType : "application/json");
    }

    /**
     * 同协议 SSE 逐行透传，每个事件结束时 flush，同时采集用量与响应预览。
     *
     * <p>收到第一段有效数据（开启内容检测时要等检测放行）才提交响应头：此前的断流、报错都还能换渠道。
     * 流结束时没见到结束标记，或中途收到上游的错误事件，一律抛出 {@link UpstreamStreamException}。
     */
    private void streamPassthrough(RelayContext ctx, ProtocolAdapter upstreamProtocol, UpstreamResponse upstream,
                                   InputStream in, ResponseQualityInspector.StreamQualityGate gate,
                                   Runnable onBeforeCommit) throws IOException {
        ResponsePreviewCapture.StreamCollector collector =
                ResponsePreviewCapture.newStreamCollector(traceProperties, json);
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        List<String> held = new ArrayList<>();
        List<JsonNode> heldUsage = new ArrayList<>();
        OutputStream out = null;
        boolean finished = false;
        String upstreamError = null;

        try {
            String line;
            while ((line = readLine(reader)) != null) {
                boolean isData = line.startsWith("data:");
                JsonNode event = null;
                if (isData) {
                    String data = line.substring(5).trim();
                    finished |= "[DONE]".equals(data);
                    event = collector.onRawSseData(data);
                }
                if (event != null) {
                    String error = StreamSignals.errorOf(event);
                    if (error != null) {
                        if (out == null) throw new UpstreamStreamException("upstream reported an error: " + error, false);
                        upstreamError = error;
                    }
                    finished |= StreamSignals.isTerminal(event);
                    if (gate != null && !gate.released()) gate.onSignal(ResponseQualityInspector.inspectRawStreamEvent(event));
                }
                if (out != null) {
                    if (event != null) upstreamProtocol.readUsage(event, ctx.usage());
                    writeLine(ctx, out, line);
                    continue;
                }
                held.add(line);
                if (event != null) heldUsage.add(event);
                if (gate == null ? isData : gate.released()) {
                    out = commitHeld(ctx, upstreamProtocol, upstream, held, heldUsage, onBeforeCommit);
                }
            }
            if (upstreamError != null) throw new UpstreamStreamException("upstream reported an error: " + upstreamError, true);
            if (!finished) throw new UpstreamStreamException("upstream closed the stream before it finished", false);
            if (out == null) {
                gate.onStreamEnd();
                out = commitHeld(ctx, upstreamProtocol, upstream, held, heldUsage, onBeforeCommit);
            }
            write(out, new byte[0], true);
        } finally {
            finishPreview(ctx, collector);
        }
    }

    private static OutputStream commitHeld(RelayContext ctx, ProtocolAdapter upstreamProtocol, UpstreamResponse upstream,
                                           List<String> held, List<JsonNode> heldUsage, Runnable onBeforeCommit)
            throws IOException {
        onBeforeCommit.run();
        commitPassthroughHeaders(ctx.response(), upstream);
        for (JsonNode event : heldUsage) upstreamProtocol.readUsage(event, ctx.usage());
        OutputStream out = ctx.response().getOutputStream();
        for (String line : held) writeLine(ctx, out, line);
        held.clear();
        heldUsage.clear();
        return out;
    }

    private static void writeLine(RelayContext ctx, OutputStream out, String line) throws ClientDisconnectedException {
        if (!line.isEmpty()) ctx.firstByte();
        write(out, (line + "\n").getBytes(StandardCharsets.UTF_8), line.isEmpty());
    }

    /** 将统一非流式响应编码为入口协议 JSON 并返回。 */
    private void writeCanonicalResponse(RelayContext ctx, CanonicalResponse canonical, List<CanonicalTool> tools) throws IOException {
        canonical.usage().applyTo(ctx.usage());
        if (ctx.usage().output == 0) ctx.deliveredTokens(TokenEstimator.ofJson(json.valueToTree(canonical.content())));
        ctx.responsePreview(ResponsePreviewCapture.fromCanonical(canonical, traceProperties, json));
        ObjectNode encoded = ctx.protocol().encodeResponse(canonical, tools);
        HttpServletResponse res = ctx.response();
        res.setStatus(200);
        res.setContentType("application/json");
        writeBody(res.getOutputStream(), json.writeValueAsBytes(encoded));
    }

    /** 跨协议转发成功的响应：上游协议 → 统一 IR → 入口协议，流式与非流式共用同一套失败判定。 */
    public void translate(RelayContext ctx, ProtocolAdapter upstreamProtocol, UpstreamResponse upstream,
                          CanonicalRequest request, String externalModel, FallbackPolicy.FallbackTriggers triggers,
                          boolean allowContentFallback, Runnable onBeforeCommit) throws IOException {
        boolean inspect = allowContentFallback && triggers != null && triggers.needsResponseInspection();
        try (InputStream in = upstream.body()) {
            if (ctx.stream()) {
                translateStream(ctx, upstreamProtocol, in, request, externalModel,
                        inspect ? new ResponseQualityInspector.StreamQualityGate(triggers) : null, onBeforeCommit);
                return;
            }
            byte[] body = readAll(in);
            rejectErrorBody(body);
            CanonicalResponse decoded;
            try {
                decoded = upstreamProtocol.decodeResponse(json.readTree(body), externalModel);
            } catch (JacksonException e) {
                throw new UpstreamStreamException("upstream returned a malformed body: " + snippet(body), false);
            }
            if (inspect) {
                ResponseQualityInspector.InspectionResult check = ResponseQualityInspector.inspectCanonical(decoded, triggers);
                if (check.rejected()) {
                    throw new ResponseFallbackTriggeredException(check.fallbackReasonCode(), check.detail());
                }
            }
            onBeforeCommit.run();
            writeCanonicalResponse(ctx, decoded, request.tools());
        }
    }

    /**
     * 逐帧解码上游 SSE 并实时编码为入口协议输出。响应头延迟到第一帧输出时才提交；
     * 上游报错、断流或缺结束标记一律抛出 {@link UpstreamStreamException}，绝不补一个「正常结束」。
     */
    private void translateStream(RelayContext ctx, ProtocolAdapter upstreamProtocol, InputStream in,
                                 CanonicalRequest request, String externalModel,
                                 ResponseQualityInspector.StreamQualityGate gate, Runnable onBeforeCommit)
            throws IOException {
        StreamDecoder decoder = upstreamProtocol.newStreamDecoder(externalModel);
        StreamEncoder encoder = ctx.protocol().newStreamEncoder(externalModel, request.tools());
        ResponsePreviewCapture.StreamCollector collector =
                ResponsePreviewCapture.newStreamCollector(traceProperties, json);
        FrameWriter out = new FrameWriter(ctx, onBeforeCommit, gate == null);
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        boolean finished = false;
        try {
            String line;
            while ((line = readLine(reader)) != null) {
                if (!line.startsWith("data:")) continue;
                JsonNode data = parseData(line.substring(5).trim());
                if (data == null) continue;
                String error = StreamSignals.errorOf(data);
                if (error != null) throw new UpstreamStreamException("upstream reported an error: " + error, false);
                for (CanonicalStreamEvent event : decoder.decode(data)) {
                    finished |= event instanceof CanonicalStreamEvent.MessageEnd;
                    collector.onCanonicalEvent(event);
                    if (gate != null && !gate.released()) gate.onCanonicalEvent(event);
                    out.accept(event, encoder.encode(event));
                    if (gate != null && gate.released()) out.release();
                }
            }
            if (!finished) throw new UpstreamStreamException("upstream closed the stream before it finished", false);
            if (gate != null && !gate.released()) gate.onStreamEnd();
            out.accept(null, encoder.finish());
            out.release();
        } finally {
            finishPreview(ctx, collector);
        }
    }

    private JsonNode parseData(String data) {
        if (data.isEmpty() || "[DONE]".equals(data)) return null;
        try {
            return json.readTree(data);
        } catch (JacksonException e) {
            return null;
        }
    }

    /** 把编码好的 SSE 帧写给调用方；放行之前先缓冲，用量也等放行后才计入。 */
    private static final class FrameWriter {
        private final RelayContext ctx;
        private final Runnable onBeforeCommit;
        private final List<String> buffered = new ArrayList<>();
        private CanonicalUsage bufferedUsage;
        private boolean released;
        private boolean committed;

        FrameWriter(RelayContext ctx, Runnable onBeforeCommit, boolean released) {
            this.ctx = ctx;
            this.onBeforeCommit = onBeforeCommit;
            this.released = released;
        }

        void accept(CanonicalStreamEvent event, List<String> frames) throws ClientDisconnectedException {
            if (event instanceof CanonicalStreamEvent.UsageDelta(var usage)) {
                if (released) usage.applyTo(ctx.usage());
                else bufferedUsage = usage;
            }
            if (frames == null) return;
            if (!released) {
                buffered.addAll(frames);
                return;
            }
            for (String frame : frames) writeFrame(frame);
        }

        void release() throws ClientDisconnectedException {
            if (released) return;
            released = true;
            if (bufferedUsage != null) bufferedUsage.applyTo(ctx.usage());
            for (String frame : buffered) writeFrame(frame);
            buffered.clear();
        }

        private void writeFrame(String frame) throws ClientDisconnectedException {
            if (frame == null || frame.isEmpty()) return;
            HttpServletResponse res = ctx.response();
            if (!committed) {
                committed = true;
                onBeforeCommit.run();
                res.setStatus(200);
                res.setContentType("text/event-stream; charset=utf-8");
                res.setHeader("Cache-Control", "no-cache");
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

    /** 转发向量化上游响应：读取用量并按需跨协议转换为标准 OpenAI Embeddings JSON 后写回调用方。 */
    public void writeEmbeddingResponse(RelayContext ctx, EmbeddingAdapter adapter, UpstreamResponse upstream,
                                       String externalModel, Runnable onBeforeCommit) throws IOException {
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
        onBeforeCommit.run();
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
            byte[] translated = ctx.protocol().upstreamErrorBody(status, msg).getBytes(StandardCharsets.UTF_8);
            writeBody(res.getOutputStream(), translated);
        }
    }

    /** 读完上游响应体，读失败算上游故障。 */
    public static byte[] readAll(InputStream in) throws UpstreamStreamException {
        byte[] body;
        try {
            body = in.readNBytes(MAX_RESPONSE + 1);
        } catch (IOException e) {
            throw new UpstreamStreamException(e);
        }
        if (body.length > MAX_RESPONSE) {
            throw new UpstreamStreamException("upstream response exceeds " + MAX_RESPONSE + " bytes", false);
        }
        return body;
    }

    public static String snippet(byte[] body) {
        return new String(body, 0, Math.min(body.length, ERROR_SNIPPET), StandardCharsets.UTF_8);
    }

    private void readUsage(RelayContext ctx, ProtocolAdapter upstreamProtocol, byte[] body) {
        try {
            upstreamProtocol.readUsage(json.readTree(body), ctx.usage());
        } catch (JacksonException ignored) {
            // 记账出错也不能影响返回给调用方的响应
        }
    }

    /** 各协议的输出内容都在这几个顶层字段里，外层的 id、model 等不计入。 */
    private double estimateOutput(byte[] body) {
        try {
            JsonNode root = json.readTree(body);
            return Stream.of("choices", "content", "output", "candidates")
                    .mapToDouble(k -> TokenEstimator.ofJson(root.get(k))).sum();
        } catch (JacksonException e) {
            return 0;
        }
    }

    private static void finishPreview(RelayContext ctx, ResponsePreviewCapture.StreamCollector collector) {
        ctx.responsePreview(collector.finish());
        ctx.deliveredTokens(collector.estimatedTokens());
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
