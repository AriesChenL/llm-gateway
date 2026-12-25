package com.lynn.gateway.relay;

import com.lynn.gateway.billing.Quote;
import com.lynn.gateway.billing.TokenEstimator;
import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.domain.Attempt;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.observability.TracePrefixSnapshot;
import com.lynn.gateway.protocol.ProtocolAdapter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import tools.jackson.databind.node.ObjectNode;

/** 一次转发请求在 {@link RelayFilter} 链中流转时的状态，最终生成这次请求的 trace。 */
public class RelayContext {
    private static final String UNKNOWN_MODEL = "unknown";

    private final ProtocolAdapter protocol;
    private final RelayOperation operation;
    private final HttpServletRequest request;
    private final HttpServletResponse response;
    private final UUID traceId = UUID.randomUUID();
    private final Instant startedAt = Instant.now();
    private final long startNanos = System.nanoTime();
    private final List<Attempt> attempts = new ArrayList<>();
    private final Usage usage = new Usage();

    private ApiKey apiKey;
    private ObjectNode body;
    private String model;
    private String requestedModel;
    private boolean modelResolved;
    private boolean stream;
    private Quote quote;
    private Long channelId;
    private String upstreamModel;
    private BigDecimal channelPriceMultiplier = BigDecimal.ONE;
    private Integer statusCode;
    private String error;
    private Integer ttftMs;
    private Supplier<TracePrefixSnapshot> deferredPrefixSnapshot;
    private String fallbackFromModel;
    private String fallbackReason;
    private String clientApp;
    private String sessionId;
    private Map<String, String> customHeaders;
    private String responsePreview;
    private final List<Runnable> finishers = new ArrayList<>();
    private double deliveredTokens;
    private boolean usageEstimated;

    public RelayContext(ProtocolAdapter protocol, HttpServletRequest request, HttpServletResponse response) {
        this(protocol, RelayOperation.CHAT, request, response);
    }

    public RelayContext(ProtocolAdapter protocol, RelayOperation operation,
                        HttpServletRequest request, HttpServletResponse response) {
        this.protocol = protocol;
        this.operation = operation == null ? RelayOperation.CHAT : operation;
        this.request = request;
        this.response = response;
    }

    public ProtocolAdapter protocol() { return protocol; }
    public boolean isEmbedding() { return operation == RelayOperation.EMBEDDING; }
    /** 写入 Trace 与 Prometheus 指标的入口协议标识（向量请求独立标记为 openai_embeddings）。 */
    public String traceProtocol() { return isEmbedding() ? "openai_embeddings" : protocol.id(); }
    public HttpServletRequest request() { return request; }
    public HttpServletResponse response() { return response; }
    public UUID traceId() { return traceId; }
    public Instant startedAt() { return startedAt; }
    public Usage usage() { return usage; }
    public ApiKey apiKey() { return apiKey; }
    public ObjectNode body() { return body; }
    public String model() { return model; }
    /** 指标与统计使用的模型名：目录里没有的名字由调用方随意填写，统一记为 unknown。 */
    public String reportedModel() { return modelResolved ? model : UNKNOWN_MODEL; }
    public boolean stream() { return stream; }
    public Quote quote() { return quote; }
    public BigDecimal channelPriceMultiplier() { return channelPriceMultiplier; }
    public Integer statusCode() { return statusCode; }
    public Integer ttftMs() { return ttftMs; }
    public String fallbackFromModel() { return fallbackFromModel; }
    public String clientApp() { return clientApp; }
    public String sessionId() { return sessionId; }
    public Map<String, String> customHeaders() { return customHeaders; }
    public String responsePreview() { return responsePreview; }

    /** 延迟采集 Trace 前缀指纹与脱敏快照，把哈希与 JSON 脱敏移出转发关键路径。 */
    public void deferPrefixSnapshot(Supplier<TracePrefixSnapshot> supplier) {
        this.deferredPrefixSnapshot = supplier;
    }

    public boolean hasPrefixSnapshotSource() {
        return deferredPrefixSnapshot != null;
    }

    public void clientApp(String clientApp) {
        this.clientApp = clientApp;
    }

    public void session(String sessionId, Map<String, String> customHeaders) {
        this.sessionId = sessionId;
        this.customHeaders = customHeaders == null || customHeaders.isEmpty() ? null : Map.copyOf(customHeaders);
    }

    public void responsePreview(String responsePreview) {
        this.responsePreview = responsePreview;
    }

    /** 跨模型降级或预算超限降级时切换实际执行模型，保留首次切换前的原始主模型名。 */
    public void switchedModel(String targetModel, String reason) {
        if (targetModel == null || targetModel.equals(this.model)) return;
        if (this.fallbackFromModel == null) {
            this.fallbackFromModel = this.model;
        }
        this.fallbackReason = reason;
        this.model = targetModel;
    }

    public void authenticated(ApiKey apiKey) { this.apiKey = apiKey; }

    /** 知道调用方和模型之后才开始记 trace。 */
    public boolean traceable() { return apiKey != null && model != null; }

    public void parsed(ObjectNode body, String model, boolean stream) {
        this.body = body;
        this.model = model;
        this.stream = stream;
    }

    /** 登记请求结束（无论成败）时要做的清理，如归还占用的额度。 */
    public void onFinish(Runnable action) { finishers.add(action); }

    public void finish() { finishers.forEach(Runnable::run); }

    public long estimatedInputTokens() { return Math.round(TokenEstimator.ofJson(body)); }

    /** 已读到的上游输出内容的估算 Token 数，仅在上游没给完整用量时使用。 */
    public void deliveredTokens(double tokens) { this.deliveredTokens = tokens; }

    /**
     * 上游没给用量，或在最后的用量帧之前中断时，按已发送的请求与已收到的内容估算，避免按 0 计费。
     * 只处理上游确实成功应答过的请求。
     */
    public void estimateMissingUsage() {
        if (channelId == null || statusCode == null || statusCode / 100 != 2) return;
        boolean noUsage = usage.totalInput() == 0 && usage.output == 0;
        if (noUsage) {
            usage.input = estimatedInputTokens();
            usageEstimated = usage.input > 0;
        }
        long delivered = Math.round(deliveredTokens);
        if (delivered > usage.output && (noUsage || error != null)) {
            usage.output = delivered;
            usageEstimated = true;
        }
    }

    public void quoted(Quote quote) { this.quote = quote; }

    /** 把调用方发来的名字（可能是别名）换成统一的对外模型名。 */
    public void resolvedModel(String canonical) {
        if (!canonical.equals(model)) requestedModel = model;
        this.model = canonical;
        this.modelResolved = true;
    }

    public void attempted(Attempt attempt) { attempts.add(attempt); }

    public void channelPriceMultiplier(BigDecimal multiplier) {
        this.channelPriceMultiplier = multiplier == null ? BigDecimal.ONE : multiplier;
    }

    /** 记录最终把响应返回给调用方的渠道及该渠道的计费倍率。 */
    public void servedBy(long channelId, String upstreamModel, int statusCode, BigDecimal priceMultiplier) {
        this.channelId = channelId;
        this.upstreamModel = upstreamModel;
        this.statusCode = statusCode;
        this.channelPriceMultiplier = priceMultiplier == null ? BigDecimal.ONE : priceMultiplier;
    }

    public void failed(Integer statusCode, String error) {
        if (statusCode != null) this.statusCode = statusCode;
        this.error = error;
    }

    public void firstByte() {
        if (ttftMs == null) ttftMs = elapsedMs();
    }

    public int elapsedMs() {
        return (int) ((System.nanoTime() - startNanos) / 1_000_000);
    }

    public RequestLog toLog(BigDecimal cost, int finalDurationMs) {
        TracePrefixSnapshot snap = deferredPrefixSnapshot != null ? deferredPrefixSnapshot.get() : null;
        if (snap == null) snap = TracePrefixSnapshot.EMPTY;
        return new RequestLog(traceId, startedAt.plusMillis(finalDurationMs).atOffset(ZoneOffset.UTC), apiKey.userId(), apiKey.id(), traceProtocol(), reportedModel(),
                modelResolved ? requestedModel : model, stream, channelId,
                upstreamModel, statusCode, error, List.copyOf(attempts), ttftMs, finalDurationMs,
                usage.input, usage.output, usage.cacheRead, usage.cacheWrite, cost,
                snap.systemHash(), snap.prefixHash(), snap.messageCount(), snap.requestPreview(),
                fallbackFromModel, fallbackReason, clientApp, sessionId, customHeaders, responsePreview,
                usageEstimated);
    }
}
