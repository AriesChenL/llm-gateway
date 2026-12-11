package com.lynn.gateway;

import com.lynn.gateway.Store.ApiKey;
import com.lynn.gateway.Store.Channel;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@RestController
public class RelayController {
    private static final Logger log = LoggerFactory.getLogger(RelayController.class);
    // base64 images inflate ~1/3; 30MB covers several large images per request
    static final int MAX_BODY = 30 * 1024 * 1024;

    private final Store store;
    private final JsonMapper json;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    public RelayController(Store store, JsonMapper json) {
        this.store = store;
        this.json = json;
    }

    @PostMapping("/v1/chat/completions")
    public void openai(HttpServletRequest req, HttpServletResponse res) throws IOException {
        relay(Protocol.OPENAI, req, res);
    }

    @PostMapping("/v1/messages")
    public void anthropic(HttpServletRequest req, HttpServletResponse res) throws IOException {
        relay(Protocol.ANTHROPIC, req, res);
    }

    @GetMapping("/v1/models")
    public Map<String, Object> models(HttpServletRequest req, HttpServletResponse res) {
        if (store.findKey(Protocol.OPENAI.clientKey(req)).isEmpty()) {
            res.setStatus(401);
            return Map.of("error", Map.of("type", "authentication_error", "message", "invalid api key"));
        }
        return Map.of("object", "list", "data", store.models().stream()
                .map(m -> Map.of("id", m, "object", "model", "owned_by", "gateway")).toList());
    }

    private void relay(Protocol p, HttpServletRequest req, HttpServletResponse res) throws IOException {
        Trace t = new Trace(p);
        res.setHeader("x-trace-id", t.traceId.toString());

        Optional<ApiKey> key = store.findKey(p.clientKey(req));
        if (key.isEmpty()) {
            error(res, p, 401, "authentication_error", "invalid api key");
            return;
        }
        byte[] raw = req.getInputStream().readNBytes(MAX_BODY + 1);
        if (raw.length > MAX_BODY) {
            error(res, p, 413, "invalid_request_error", "request body exceeds " + MAX_BODY + " bytes");
            return;
        }
        ObjectNode body;
        try {
            if (!(json.readTree(raw) instanceof ObjectNode o)) throw new IllegalArgumentException();
            body = o;
        } catch (JacksonException | IllegalArgumentException e) {
            error(res, p, 400, "invalid_request_error", "body must be a JSON object");
            return;
        }
        t.userId = key.get().userId();
        t.apiKeyId = key.get().id();
        t.model = body.path("model").asString("");
        t.stream = body.path("stream").asBoolean(false);
        if (t.model.isEmpty()) {
            error(res, p, 400, "invalid_request_error", "model is required");
            return;
        }

        Store.Billing billing = store.billing(t.userId, t.model);
        try {
            if (!billing.priced()) {
                t.statusCode = 503;
                error(res, p, 503, "model_not_available", "model " + t.model + " has no price configured");
                return;
            }
            if (billing.balance().signum() <= 0) {
                t.statusCode = 402;
                error(res, p, 402, "insufficient_quota", "insufficient balance");
                return;
            }
            List<Channel> channels = ChannelRouter.order(store.channels(p, t.model),
                    t.apiKeyId + "\n" + t.model + "\n" + p.affinitySource(body));
            if (channels.isEmpty()) {
                t.statusCode = 503;
                error(res, p, 503, "model_not_available", "no channel serves model " + t.model);
                return;
            }
            p.prepare(body, t.stream);
            for (Channel ch : channels) {
                if (tryChannel(p, ch, body, req, res, t)) return;
            }
            t.statusCode = 502;
            t.error = "all channels failed";
            error(res, p, 502, "upstream_error", "all upstream channels failed, trace " + t.traceId);
        } catch (IOException e) {
            // client went away or upstream broke mid-stream; whatever usage we saw is still billed and logged
            t.error = e.toString();
        } finally {
            t.durationMs = t.elapsedMs();
            // post-paid: concurrent requests can push a balance slightly below zero; the next request is then refused
            t.cost = billing.cost(t.usage);
            try {
                store.finish(t);
            } catch (RuntimeException e) {
                log.error("failed to charge and write trace {}, cost {} not charged", t.traceId, t.cost, e);
            }
        }
    }

    /** @return true if the response was sent to the client (success or a non-retryable error). */
    private boolean tryChannel(Protocol p, Channel ch, ObjectNode body, HttpServletRequest req,
                               HttpServletResponse res, Trace t) throws IOException {
        long started = System.nanoTime();
        String upstreamModel = ch.modelMap().getOrDefault(t.model, t.model);
        body.put("model", upstreamModel);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(stripSlash(ch.baseUrl()) + p.path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        p.auth(b, ch.apiKey(), req);

        HttpResponse<InputStream> up;
        try {
            up = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            t.attempts.add(new Trace.Attempt(ch.id(), 0, e.toString(), ms(started)));
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        int status = up.statusCode();
        if (status == 429 || status >= 500) {
            String err;
            try (InputStream in = up.body()) {
                err = new String(in.readNBytes(2048), StandardCharsets.UTF_8);
            }
            t.attempts.add(new Trace.Attempt(ch.id(), status, err, ms(started)));
            return false;
        }
        t.attempts.add(new Trace.Attempt(ch.id(), status, null, ms(started)));
        t.channelId = ch.id();
        t.upstreamModel = upstreamModel;
        t.statusCode = status;
        res.setStatus(status);
        res.setContentType(up.headers().firstValue("content-type").orElse("application/json"));
        try (InputStream in = up.body()) {
            if (t.stream && status == 200) pipeSse(p, in, res.getOutputStream(), t);
            else pipeBody(p, in, res.getOutputStream(), t, status);
        }
        return true;
    }

    private void pipeSse(Protocol p, InputStream in, OutputStream out, Trace t) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            if (t.ttftMs == null && !line.isEmpty()) t.ttftMs = t.elapsedMs();
            if (line.startsWith("data:") && line.contains("\"usage\"")) {
                try {
                    p.readUsage(json.readTree(line.substring(5)), t.usage);
                } catch (JacksonException ignored) {
                    // never break the client's stream over our own bookkeeping
                }
            }
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            if (line.isEmpty()) out.flush();
        }
        out.flush();
    }

    private void pipeBody(Protocol p, InputStream in, OutputStream out, Trace t, int status) throws IOException {
        byte[] bytes = in.readAllBytes();
        if (status == 200) {
            try {
                p.readUsage(json.readTree(bytes), t.usage);
            } catch (JacksonException ignored) {
                // pass through as-is
            }
        } else {
            t.error = new String(bytes, 0, Math.min(bytes.length, 2048), StandardCharsets.UTF_8);
        }
        out.write(bytes);
        out.flush();
    }

    private static void error(HttpServletResponse res, Protocol p, int status, String type, String msg) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getOutputStream().write(p.errorJson(type, msg).getBytes(StandardCharsets.UTF_8));
    }

    private static String stripSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static long ms(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
