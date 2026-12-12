package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.PlaygroundChatResult.ChunkEvent;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.DoneResult;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.ErrorResult;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.MetaEvent;
import com.lynn.gateway.relay.ClientDisconnectedException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import tools.jackson.databind.json.JsonMapper;

/** Playground 的 HTTP 响应输出实现：流式走标准 SSE，非流式走结构化 JSON。 */
final class PlaygroundHttpSink implements PlaygroundService.EventSink {
    private final HttpServletResponse res;
    private final boolean stream;
    private final JsonMapper json;
    private boolean sseStarted;

    PlaygroundHttpSink(HttpServletResponse res, boolean stream, JsonMapper json) {
        this.res = res;
        this.stream = stream;
        this.json = json;
    }

    @Override
    public void onMeta(MetaEvent meta) throws ClientDisconnectedException {
        if (!stream) return;
        ensureSseHeaders();
        writeSse("meta", meta);
    }

    @Override
    public void onChunk(ChunkEvent chunk) throws ClientDisconnectedException {
        if (!stream) return;
        ensureSseHeaders();
        writeSse("chunk", chunk);
    }

    @Override
    public void onDone(DoneResult done) throws ClientDisconnectedException {
        if (stream) {
            ensureSseHeaders();
            writeSse("done", done);
            return;
        }
        writeJson(200, done);
    }

    @Override
    public void onError(ErrorResult error) throws ClientDisconnectedException {
        if (stream) {
            ensureSseHeaders();
            writeSse("error", error);
            return;
        }
        // 上游返回 401 时 HTTP 状态码用 502（真实状态码 401 保留在 JSON body 中），避免前端误判管理员 Token 过期而登出
        int httpStatus = error.status() == 401 ? 502 : Math.clamp(error.status(), 400, 599);
        writeJson(httpStatus, error);
    }

    private void ensureSseHeaders() {
        if (sseStarted) return;
        sseStarted = true;
        res.setStatus(200);
        res.setContentType("text/event-stream; charset=utf-8");
        res.setHeader("Cache-Control", "no-cache");
        res.setHeader("X-Accel-Buffering", "no");
    }

    private void writeSse(String event, Object payload) throws ClientDisconnectedException {
        String frame = "event: " + event + "\ndata: " + json.writeValueAsString(payload) + "\n\n";
        try {
            OutputStream out = res.getOutputStream();
            out.write(frame.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            throw new ClientDisconnectedException(e);
        }
    }

    private void writeJson(int status, Object payload) throws ClientDisconnectedException {
        res.setStatus(status);
        res.setContentType("application/json; charset=utf-8");
        try {
            OutputStream out = res.getOutputStream();
            out.write(json.writeValueAsBytes(payload));
            out.flush();
        } catch (IOException e) {
            throw new ClientDisconnectedException(e);
        }
    }
}
