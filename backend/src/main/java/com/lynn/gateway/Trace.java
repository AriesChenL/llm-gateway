package com.lynn.gateway;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** One request's trace, written to request_logs when the request ends. */
public class Trace {
    public record Attempt(long channelId, int status, String error, long ms) {}

    public static class Usage {
        public long input, output, cacheRead, cacheWrite;
    }

    public final UUID traceId = UUID.randomUUID();
    public final long startNanos = System.nanoTime();
    public final Protocol protocol;
    public long userId, apiKeyId;
    public String model;
    public boolean stream;
    public Long channelId;
    public String upstreamModel;
    public Integer statusCode;
    public String error;
    public final List<Attempt> attempts = new ArrayList<>();
    public Integer ttftMs;
    public int durationMs;
    public final Usage usage = new Usage();
    public BigDecimal cost = BigDecimal.ZERO;

    public Trace(Protocol protocol) {
        this.protocol = protocol;
    }

    public int elapsedMs() {
        return (int) ((System.nanoTime() - startNanos) / 1_000_000);
    }
}
