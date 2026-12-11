package com.lynn.gateway.relay;

import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import com.lynn.gateway.upstream.UpstreamResponse;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 把上游响应原样转给调用方，顺带读取用量。读上游出错抛 {@link UpstreamStreamException}，
 * 写调用方出错抛 {@link ClientDisconnectedException}，方便熔断器区分是谁的问题。
 */
@Component
public class ResponseStreamer {
    private static final int ERROR_SNIPPET = 2048;

    private final JsonMapper json;

    public ResponseStreamer(JsonMapper json) {
        this.json = json;
    }

    /** 转发成功的响应（流式或非流式）。 */
    public void relay(RelayContext ctx, UpstreamResponse upstream) throws IOException {
        HttpServletResponse res = ctx.response();
        res.setStatus(upstream.status());
        String contentType = upstream.header("content-type");
        res.setContentType(contentType != null ? contentType : "application/json");
        try (InputStream in = upstream.body()) {
            if (ctx.stream()) streamEvents(ctx, in, res.getOutputStream());
            else writeBody(res.getOutputStream(), readUsage(ctx, readAll(in)));
        }
    }

    /** 把上游的错误响应原样返回给调用方（调用方自己的请求问题，不切换渠道）。 */
    public void relayError(RelayContext ctx, int status, String contentType, byte[] body) throws IOException {
        HttpServletResponse res = ctx.response();
        res.setStatus(status);
        res.setContentType(contentType);
        ctx.failed(null, snippet(body));
        writeBody(res.getOutputStream(), body);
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

    /** SSE：逐行转发，每个事件结束时 flush，调用方能实时看到输出。 */
    private void streamEvents(RelayContext ctx, InputStream in, OutputStream out) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = readLine(reader)) != null) {
            if (!line.isEmpty()) ctx.firstByte();
            if (line.startsWith("data:") && line.contains("\"usage\"")) readUsage(ctx, line.substring(5));
            write(out, (line + "\n").getBytes(StandardCharsets.UTF_8), line.isEmpty());
        }
        write(out, new byte[0], true);
    }

    private byte[] readUsage(RelayContext ctx, byte[] body) {
        readUsage(ctx, new String(body, StandardCharsets.UTF_8));
        return body;
    }

    private void readUsage(RelayContext ctx, String jsonText) {
        try {
            ctx.protocol().readUsage(json.readTree(jsonText), ctx.usage());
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
