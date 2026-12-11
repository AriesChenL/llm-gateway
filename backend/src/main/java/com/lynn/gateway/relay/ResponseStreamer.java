package com.lynn.gateway.relay;

import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** 把上游响应原样转给调用方，顺带读取用量。 */
@Component
public class ResponseStreamer {
    private final JsonMapper json;

    public ResponseStreamer(JsonMapper json) {
        this.json = json;
    }

    public void relay(RelayContext ctx, HttpResponse<InputStream> upstream) throws IOException {
        HttpServletResponse res = ctx.response();
        res.setStatus(upstream.statusCode());
        res.setContentType(upstream.headers().firstValue("content-type").orElse("application/json"));
        try (InputStream in = upstream.body()) {
            if (ctx.stream() && upstream.statusCode() == 200) streamEvents(ctx, in, res.getOutputStream());
            else copyBody(ctx, in, res.getOutputStream(), upstream.statusCode());
        }
    }

    /** SSE：逐行转发，每个事件结束时 flush，调用方能实时看到输出。 */
    private void streamEvents(RelayContext ctx, InputStream in, OutputStream out) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            if (!line.isEmpty()) ctx.firstByte();
            if (line.startsWith("data:") && line.contains("\"usage\"")) readUsage(ctx, line.substring(5));
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            if (line.isEmpty()) out.flush();
        }
        out.flush();
    }

    private void copyBody(RelayContext ctx, InputStream in, OutputStream out, int status) throws IOException {
        byte[] bytes = in.readAllBytes();
        if (status == 200) readUsage(ctx, new String(bytes, StandardCharsets.UTF_8));
        else ctx.failed(null, new String(bytes, 0, Math.min(bytes.length, 2048), StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    private void readUsage(RelayContext ctx, String jsonText) {
        try {
            ctx.protocol().readUsage(json.readTree(jsonText), ctx.usage());
        } catch (JacksonException ignored) {
            // 记账出错也不能影响返回给调用方的响应
        }
    }
}
