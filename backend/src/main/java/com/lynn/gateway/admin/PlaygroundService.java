package com.lynn.gateway.admin;

import com.lynn.gateway.admin.PlaygroundStreamAccumulator.ParsedSseFrame;
import com.lynn.gateway.admin.dto.PlaygroundChatRequest;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.AssistantInfo;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.AttemptInfo;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.ChunkEvent;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.DoneResult;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.ErrorResult;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.MetaEvent;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.RequestInfo;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.ResponseInfo;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.RoutingInfo;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.SseEvent;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.TimingInfo;
import com.lynn.gateway.admin.dto.PlaygroundChatResult.UsageInfo;
import com.lynn.gateway.billing.PricingPolicy;
import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.ChannelHealthStatus;
import com.lynn.gateway.breaker.RetryAfter;
import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.domain.Attempt;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.entity.RequestLogEntity;
import com.lynn.gateway.observability.TraceDiagnostics;
import com.lynn.gateway.observability.TracePrefixSnapshot;
import com.lynn.gateway.observability.TraceProperties;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.protocol.ProtocolRegistry;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.CanonicalUsage;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import com.lynn.gateway.protocol.ir.StreamDecoder;
import com.lynn.gateway.protocol.ir.StreamEncoder;
import com.lynn.gateway.relay.ChannelExecutionSupport;
import com.lynn.gateway.relay.ClientDisconnectedException;
import com.lynn.gateway.relay.FallbackRequestSanitizer;
import com.lynn.gateway.relay.ResponseStreamer;
import com.lynn.gateway.relay.UpstreamStreamException;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.RequestLogRepository;
import com.lynn.gateway.routing.ChannelSelector;
import com.lynn.gateway.routing.FallbackRoutePlanner;
import com.lynn.gateway.upstream.UpstreamClient;
import com.lynn.gateway.upstream.UpstreamResponse;
import com.lynn.gateway.upstream.sdk.SdkInvocationException;
import com.lynn.gateway.upstream.sdk.VendorSdkExecutor;
import com.lynn.gateway.upstream.sdk.VendorSdkRegistry;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 管理端 Playground（模型调试台）核心服务：
 * <ul>
 *   <li>经 {@link ProtocolRegistry} 与 {@link ProtocolAdapter} 多态构造各入口协议标准请求体，新增协议无需修改本类</li>
 *   <li>完整复用网关路由策略（亲和哈希、熔断跳过与自动故障切换）、同协议直通与跨协议官方 SDK 适配、渠道独立代理与单价计费</li>
 *   <li>支持流式（SSE 实时推送 {@code meta} / {@code chunk} / {@code done} / {@code error}）与非流式全链路观测</li>
 *   <li>将每次调试记录安全落库到 {@code request_logs}（不扣用户余额），返回可直达「请求 Trace」页的 {@code x-trace-id}</li>
 * </ul>
 */
@Service
public class PlaygroundService {
    private static final Logger log = LoggerFactory.getLogger(PlaygroundService.class);

    private static final Set<String> SENSITIVE_RESPONSE_HEADERS = Set.of(
            "set-cookie", "authorization", "x-api-key", "proxy-authenticate");
    private static final int MAX_ERROR_STORAGE_LEN = 2048;

    private final RelayCatalog catalog;
    private final ChannelRepository channelRepo;
    private final ChannelSelector selector;
    private final ChannelHealth health;
    private final ProtocolRegistry protocols;
    private final VendorSdkRegistry sdkRegistry;
    private final UpstreamClient upstream;
    private final PricingPolicy pricing;
    private final RequestLogRepository requestLogs;
    private final TraceDiagnostics traceDiagnostics;
    private final JsonMapper json;

    @Autowired
    public PlaygroundService(RelayCatalog catalog,
                             ChannelRepository channelRepo,
                             ChannelSelector selector,
                             ChannelHealth health,
                             ProtocolRegistry protocols,
                             VendorSdkRegistry sdkRegistry,
                             UpstreamClient upstream,
                             PricingPolicy pricing,
                             RequestLogRepository requestLogs,
                             TraceDiagnostics traceDiagnostics,
                             JsonMapper json) {
        this.catalog = catalog;
        this.channelRepo = channelRepo;
        this.selector = selector;
        this.health = health;
        this.protocols = protocols;
        this.sdkRegistry = sdkRegistry;
        this.upstream = upstream;
        this.pricing = pricing;
        this.requestLogs = requestLogs;
        this.traceDiagnostics = traceDiagnostics;
        this.json = json;
    }

    /** 便于单元测试使用的便捷构造器，默认启用 Trace 前缀诊断与请求快照。 */
    PlaygroundService(RelayCatalog catalog,
                      ChannelRepository channelRepo,
                      ChannelSelector selector,
                      ChannelHealth health,
                      ProtocolRegistry protocols,
                      VendorSdkRegistry sdkRegistry,
                      UpstreamClient upstream,
                      PricingPolicy pricing,
                      RequestLogRepository requestLogs,
                      JsonMapper json) {
        this(catalog, channelRepo, selector, health, protocols, sdkRegistry, upstream, pricing, requestLogs,
                new TraceDiagnostics(TraceProperties.defaults(), json), json);
    }

    /** 执行一轮 Playground 调试并按流式 / 非流式协议写入 HTTP 响应。 */
    public void chat(PlaygroundChatRequest req, HttpServletResponse res) throws IOException {
        UUID traceId = UUID.randomUUID();
        res.setHeader("x-trace-id", traceId.toString());
        boolean stream = req != null && req.resolvedStream();
        EventSink sink = new PlaygroundHttpSink(res, stream, json);
        execute(traceId, req, sink);
    }

    /** 可测试的核心执行流程，通过 {@link EventSink} 输出流式事件或非流式结果。 */
    void execute(UUID traceId, PlaygroundChatRequest req, EventSink sink) throws IOException {
        Instant startedAt = Instant.now();
        long startNanos = System.nanoTime();
        String traceIdStr = traceId.toString();

        String validationError = validateRequest(req);
        if (validationError != null) {
            sink.onError(simpleError(validationError, traceIdStr, startNanos));
            return;
        }

        boolean stream = req.resolvedStream();
        String ingressId = req.resolvedIngressProtocol();
        Optional<ProtocolAdapter> ingressOpt = protocols.findIngress(ingressId);
        if (ingressOpt.isEmpty()) {
            sink.onError(simpleError(
                    "ingressProtocol 必须是 " + String.join("、", protocols.ingressIds()),
                    traceIdStr, startNanos));
            return;
        }

        ProtocolAdapter ingressAdapter = ingressOpt.get();
        String requestedModel = req.model().trim();
        CanonicalRequest canonicalIngress = toCanonicalRequest(requestedModel, req, stream);
        ObjectNode ingressBody = ingressAdapter.buildPlaygroundRequest(canonicalIngress, req.promptCachingEnabled());
        AtomicReference<TracePrefixSnapshot> prefixSnapshotRef = new AtomicReference<>(
                traceDiagnostics.captureBody(ingressAdapter, ingressBody));
        RequestInfo requestInfo = new RequestInfo(
                "POST",
                ingressAdapter.path(),
                ingressAdapter.sanitizedIngressHeaders(stream),
                ingressBody);

        if (stream) {
            try {
                sink.onMeta(new MetaEvent(traceIdStr, requestInfo));
            } catch (ClientDisconnectedException e) {
                return;
            }
        }

        Optional<String> resolved = catalog.resolveModel(requestedModel);
        if (resolved.isEmpty()) {
            String msg = "模型「" + requestedModel + "」不在模型目录中，请先在模型管理页配置";
            boolean stored = saveTrace(traceId, ingressId, requestedModel, null, stream,
                    null, null, 404, msg, List.of(), null, ChannelExecutionSupport.elapsedMs(startNanos),
                    CanonicalUsage.EMPTY, BigDecimal.ZERO, prefixSnapshotRef.get(), null, null);
            sink.onError(new ErrorResult(true, 404, "model_not_found", msg, msg, traceIdStr, stored,
                    requestInfo, errorResponseSnapshot(404, traceIdStr, ingressAdapter.errorBody("model_not_found", msg), List.of()),
                    emptyRouting(List.of()), new TimingInfo(null, ChannelExecutionSupport.elapsedMs(startNanos))));
            return;
        }

        String canonicalModel = resolved.get();
        String aliasRequested = canonicalModel.equals(requestedModel) ? null : requestedModel;

        boolean directChannel = req.channelId() != null;
        FallbackRoutePlanner.Plan routePlan = resolveCandidatePlans(
                req, directChannel, canonicalModel, aliasRequested, traceId, traceIdStr,
                ingressAdapter, requestInfo, prefixSnapshotRef.get(), stream, startNanos, sink);
        if (routePlan == null) {
            return;
        }

        boolean multiModel = routePlan.multiModel();
        List<AttemptInfo> attemptInfos = new ArrayList<>();
        List<Attempt> domainAttempts = new ArrayList<>();
        boolean triedAny = false;
        FailureDetail lastFailure = null;
        Map<String, CanonicalRequest> decodedIrByModel = new LinkedHashMap<>();

        for (int execIdx = 0; execIdx < routePlan.executions().size(); execIdx++) {
            FallbackRoutePlanner.StepExecution exec = routePlan.executions().get(execIdx);
            String candidateModel = exec.candidateModel();
            boolean isFallback = exec.isFallbackModel();
            boolean channelSwitched = execIdx > 0;
            boolean applySanitize = !directChannel && routePlan.sanitizeOnFallback() && (channelSwitched || isFallback);
            String fallbackFrom = isFallback ? canonicalModel : null;
            String fallbackReason = isFallback ? (routePlan.customPolicy() ? "custom_fallback" : "model_fallback") : null;
            String attemptModel = multiModel ? candidateModel : null;

            if (exec.channel() == null) {
                attemptInfos.add(new AttemptInfo(exec.unavailableChannelId(), "#" + exec.unavailableChannelId(), "",
                        candidateModel, 0, 0, exec.unavailableReason()));
                domainAttempts.add(new Attempt(exec.unavailableChannelId(), 0, exec.unavailableReason(), 0, attemptModel));
                continue;
            }

            Channel channel = exec.channel();
            String upstreamModel = channel.upstreamModel(candidateModel);
            boolean skipBreaker = directChannel || exec.ignoreBreaker();
            if (!skipBreaker && !health.tryAcquire(channel.id())) {
                ChannelHealthStatus status = health.status(channel.id());
                String reason = ChannelExecutionSupport.breakerSkipReason(status);
                attemptInfos.add(new AttemptInfo(channel.id(), channel.name(), channel.protocol(),
                        upstreamModel, ChannelExecutionSupport.SKIPPED_BY_BREAKER, 0, reason));
                domainAttempts.add(new Attempt(channel.id(), ChannelExecutionSupport.SKIPPED_BY_BREAKER, reason, 0, attemptModel));
                continue;
            }

            triedAny = true;
            ProtocolAdapter upstreamAdapter = protocols.require(channel.protocol());
            boolean sameProtocol = ingressAdapter.id().equals(upstreamAdapter.id());

            ChannelOutcome outcome;
            try {
                if (sameProtocol) {
                    ObjectNode effectiveBody = applySanitize
                            ? FallbackRequestSanitizer.sanitizePassthroughBody(
                                    upstreamAdapter.protocol(), ingressBody, channelSwitched, isFallback).body()
                            : ingressBody;
                    outcome = executePassthrough(
                            traceIdStr, startNanos, ingressAdapter, upstreamAdapter, channel,
                            candidateModel, upstreamModel, effectiveBody, stream, skipBreaker,
                            attemptInfos, domainAttempts, prefixSnapshotRef, sink);
                } else {
                    CanonicalRequest decodedIr = decodedIrByModel.computeIfAbsent(
                            candidateModel, m -> ingressAdapter.decodeRequest(ingressBody, m, stream));
                    CanonicalRequest effectiveIr = applySanitize
                            ? FallbackRequestSanitizer.sanitizeCanonicalRequest(
                                    decodedIr, upstreamAdapter.protocol(), channelSwitched, isFallback)
                            : decodedIr;
                    outcome = executeSdk(
                            traceIdStr, startNanos, ingressAdapter, upstreamAdapter, channel,
                            candidateModel, upstreamModel, effectiveIr, stream, skipBreaker,
                            attemptInfos, domainAttempts, prefixSnapshotRef, sink);
                }
            } catch (ClientDisconnectedException e) {
                long totalMs = ChannelExecutionSupport.elapsedMs(startNanos);
                saveTrace(traceId, ingressId, candidateModel, aliasRequested, stream,
                        channel.id(), upstreamModel, 499, "client disconnected",
                        domainAttempts, null, totalMs, CanonicalUsage.EMPTY, BigDecimal.ZERO,
                        prefixSnapshotRef.get(), fallbackFrom, fallbackReason);
                return;
            }

            if (attemptModel != null && !domainAttempts.isEmpty()) {
                Attempt last = domainAttempts.getLast();
                if (last.model() == null) {
                    domainAttempts.set(domainAttempts.size() - 1,
                            new Attempt(last.channelId(), last.status(), last.error(), last.ms(), attemptModel));
                }
            }

            switch (outcome) {
                case ChannelOutcome.Succeeded s -> {
                    if (!directChannel && s.ttftMs() != null) {
                        health.recordTtft(channel.id(), channel.name(), s.ttftMs());
                    }
                    long totalMs = ChannelExecutionSupport.elapsedMs(startNanos);
                    UsageInfo usageInfo = buildUsageInfo(s.usage(), candidateModel, startedAt, channel.priceMultiplier());
                    RoutingInfo routing = new RoutingInfo(
                            channel.id(), channel.name(), upstreamAdapter.id(), upstreamModel,
                            hasProxy(channel), Math.max(0, attemptInfos.size() - 1), List.copyOf(attemptInfos));
                    boolean stored = saveTrace(traceId, ingressId, candidateModel, aliasRequested, stream,
                            channel.id(), upstreamModel, s.response().status(), null,
                            domainAttempts, s.ttftMs(), totalMs, s.usage(), usageInfo.costUsd(),
                            prefixSnapshotRef.get(), fallbackFrom, fallbackReason);
                    DoneResult done = new DoneResult(
                            traceIdStr, stored, requestInfo, s.response(), routing,
                            new TimingInfo(s.ttftMs(), totalMs), usageInfo, s.assistant());
                    emitDoneQuietly(sink, done);
                    return;
                }
                case ChannelOutcome.TerminalFailure f -> {
                    long totalMs = ChannelExecutionSupport.elapsedMs(startNanos);
                    RoutingInfo routing = new RoutingInfo(
                            channel.id(), channel.name(), upstreamAdapter.id(), upstreamModel,
                            hasProxy(channel), Math.max(0, attemptInfos.size() - 1), List.copyOf(attemptInfos));
                    boolean stored = saveTrace(traceId, ingressId, candidateModel, aliasRequested, stream,
                            channel.id(), upstreamModel, f.detail().status(), truncate(f.detail().rawError()),
                            domainAttempts, f.detail().ttftMs(), totalMs, f.detail().partialUsage(), BigDecimal.ZERO,
                            prefixSnapshotRef.get(), fallbackFrom, fallbackReason);
                    ErrorResult err = new ErrorResult(
                            true, f.detail().status(), f.detail().errorType(), f.detail().message(),
                            f.detail().rawError(), traceIdStr, stored, requestInfo,
                            f.detail().response(), routing, new TimingInfo(f.detail().ttftMs(), totalMs));
                    emitErrorQuietly(sink, err);
                    return;
                }
                case ChannelOutcome.FailoverFailure f -> lastFailure = f.detail();
            }
        }

        emitAllChannelsFailed(
                traceId, traceIdStr, ingressAdapter, canonicalModel, aliasRequested, stream,
                startNanos, requestInfo, prefixSnapshotRef.get(), attemptInfos, domainAttempts, triedAny, lastFailure, sink);
    }

    private String validateRequest(PlaygroundChatRequest req) {
        if (req == null) return "请求体不能为空";
        String requestedModel = req.model() == null ? "" : req.model().trim();
        if (requestedModel.isEmpty()) return "请先选择或填写模型名称";
        List<PlaygroundChatRequest.Message> messages = req.messages();
        if (messages == null || messages.isEmpty()) return "messages 不能为空，请至少输入一条用户消息";
        for (int i = 0; i < messages.size(); i++) {
            PlaygroundChatRequest.Message m = messages.get(i);
            if (m == null || m.role() == null || m.content() == null) {
                return "第 " + (i + 1) + " 条消息缺少 role 或 content";
            }
            String role = m.role().trim().toLowerCase(Locale.ROOT);
            if (!"user".equals(role) && !"assistant".equals(role)) {
                return "messages[" + i + "].role 仅支持 user 或 assistant";
            }
        }
        if (req.temperature() != null && (!Double.isFinite(req.temperature()) || req.temperature() < 0 || req.temperature() > 2)) {
            return "temperature 需在 0 到 2 之间";
        }
        if (req.maxTokens() != null && req.maxTokens() <= 0) {
            return "maxTokens 必须大于 0";
        }
        return null;
    }

    private FallbackRoutePlanner.Plan resolveCandidatePlans(PlaygroundChatRequest req,
                                                            boolean directChannel,
                                                            String canonicalModel,
                                                            String aliasRequested,
                                                            UUID traceId,
                                                            String traceIdStr,
                                                            ProtocolAdapter ingressAdapter,
                                                            RequestInfo requestInfo,
                                                            TracePrefixSnapshot prefixSnapshot,
                                                            boolean stream,
                                                            long startNanos,
                                                            EventSink sink) throws IOException {
        String ingressId = ingressAdapter.id();
        if (directChannel) {
            Optional<ChannelEntity> entityOpt = channelRepo.findById(req.channelId());
            if (entityOpt.isEmpty()) {
                String msg = "指定渠道 #" + req.channelId() + " 不存在";
                boolean stored = saveTrace(traceId, ingressId, canonicalModel, aliasRequested, stream,
                        null, null, 404, msg, List.of(), null, ChannelExecutionSupport.elapsedMs(startNanos),
                        CanonicalUsage.EMPTY, BigDecimal.ZERO, prefixSnapshot, null, null);
                sink.onError(new ErrorResult(true, 404, "channel_not_found", msg, msg, traceIdStr, stored,
                        requestInfo, errorResponseSnapshot(404, traceIdStr, ingressAdapter.errorBody("channel_not_found", msg), List.of()),
                        emptyRouting(List.of()), new TimingInfo(null, ChannelExecutionSupport.elapsedMs(startNanos))));
                return null;
            }
            Channel target = entityOpt.get().toChannel();
            if (!target.deployments().containsKey(canonicalModel)) {
                String msg = "渠道「" + target.name() + "」未部署对外模型 " + canonicalModel;
                boolean stored = saveTrace(traceId, ingressId, canonicalModel, aliasRequested, stream,
                        target.id(), null, 400, msg, List.of(), null, ChannelExecutionSupport.elapsedMs(startNanos),
                        CanonicalUsage.EMPTY, BigDecimal.ZERO, prefixSnapshot, null, null);
                sink.onError(new ErrorResult(true, 400, "model_not_served_by_channel", msg, msg, traceIdStr, stored,
                        requestInfo, errorResponseSnapshot(400, traceIdStr, ingressAdapter.errorBody("invalid_request", msg), List.of()),
                        new RoutingInfo(target.id(), target.name(), target.protocol(), null, hasProxy(target), 0, List.of()),
                        new TimingInfo(null, ChannelExecutionSupport.elapsedMs(startNanos))));
                return null;
            }
            return new FallbackRoutePlanner.Plan(false, false, true, List.of(
                    new FallbackRoutePlanner.StepExecution(canonicalModel, null, false, target,
                            true, com.lynn.gateway.domain.FallbackPolicy.FallbackTriggers.defaults(), null, null)));
        }

        FallbackRoutePlanner planner = new FallbackRoutePlanner(catalog, selector);
        FallbackRoutePlanner.Plan plan = planner.plan(canonicalModel, "playground", buildConvPrefix(req), false);
        if (!plan.anyChannelConfigured()) {
            String msg = "没有已启用渠道提供模型 " + canonicalModel + "，请前往渠道页检查配置";
            boolean stored = saveTrace(traceId, ingressId, canonicalModel, aliasRequested, stream,
                    null, null, 503, msg, List.of(), null, ChannelExecutionSupport.elapsedMs(startNanos),
                    CanonicalUsage.EMPTY, BigDecimal.ZERO, prefixSnapshot, null, null);
            sink.onError(new ErrorResult(true, 503, "model_not_available", msg, msg, traceIdStr, stored,
                    requestInfo, errorResponseSnapshot(503, traceIdStr, ingressAdapter.errorBody("model_not_available", msg), List.of()),
                    emptyRouting(List.of()), new TimingInfo(null, ChannelExecutionSupport.elapsedMs(startNanos))));
            return null;
        }
        return plan;
    }

    private void emitAllChannelsFailed(UUID traceId,
                                       String traceIdStr,
                                       ProtocolAdapter ingressAdapter,
                                       String canonicalModel,
                                       String aliasRequested,
                                       boolean stream,
                                       long startNanos,
                                       RequestInfo requestInfo,
                                       TracePrefixSnapshot prefixSnapshot,
                                       List<AttemptInfo> attemptInfos,
                                       List<Attempt> domainAttempts,
                                       boolean triedAny,
                                       FailureDetail lastFailure,
                                       EventSink sink) {
        long totalMs = ChannelExecutionSupport.elapsedMs(startNanos);
        int status;
        String errorType;
        String message;
        String rawError;
        ResponseInfo responseInfo;
        RoutingInfo routing;

        if (!triedAny) {
            status = 503;
            errorType = "upstream_unavailable";
            message = "提供模型 " + canonicalModel + " 的所有渠道当前均处于熔断状态，请稍后再试或到渠道页恢复";
            rawError = message;
            responseInfo = errorResponseSnapshot(status, traceIdStr, ingressAdapter.errorBody(errorType, message), List.of());
            routing = emptyRouting(attemptInfos);
        } else if (lastFailure != null) {
            status = lastFailure.status() >= 400 ? lastFailure.status() : 502;
            errorType = lastFailure.errorType();
            message = lastFailure.message();
            rawError = lastFailure.rawError();
            responseInfo = lastFailure.response();
            routing = new RoutingInfo(
                    lastFailure.channel().id(), lastFailure.channel().name(), lastFailure.channel().protocol(),
                    lastFailure.upstreamModel(), hasProxy(lastFailure.channel()),
                    Math.max(0, attemptInfos.size() - 1), List.copyOf(attemptInfos));
        } else {
            status = 502;
            errorType = "upstream_error";
            message = "所有上游渠道均调用失败";
            rawError = message;
            responseInfo = errorResponseSnapshot(status, traceIdStr, ingressAdapter.errorBody(errorType, message), List.of());
            routing = emptyRouting(attemptInfos);
        }

        boolean stored = saveTrace(traceId, ingressAdapter.id(), canonicalModel, aliasRequested, stream,
                routing.channelId(), routing.upstreamModel(), status, truncate(rawError),
                domainAttempts, null, totalMs, CanonicalUsage.EMPTY, BigDecimal.ZERO, prefixSnapshot, null, null);
        emitErrorQuietly(sink, new ErrorResult(true, status, errorType, message, rawError,
                traceIdStr, stored, requestInfo, responseInfo, routing, new TimingInfo(null, totalMs)));
    }

    // ---------- 同协议直通路径 ----------

    private ChannelOutcome executePassthrough(String traceIdStr,
                                              long overallStartNanos,
                                              ProtocolAdapter ingressAdapter,
                                              ProtocolAdapter upstreamAdapter,
                                              Channel channel,
                                              String canonicalModel,
                                              String upstreamModel,
                                              ObjectNode ingressBody,
                                              boolean stream,
                                              boolean directChannel,
                                              List<AttemptInfo> attemptInfos,
                                              List<Attempt> domainAttempts,
                                              AtomicReference<TracePrefixSnapshot> prefixSnapshotRef,
                                              EventSink sink) throws ClientDisconnectedException {
        long attemptStart = System.nanoTime();
        ObjectNode outgoingBody = upstreamAdapter.preparePassthroughBody(ingressBody, upstreamModel, stream);
        prefixSnapshotRef.set(traceDiagnostics.captureBody(upstreamAdapter, outgoingBody));

        UpstreamResponse res;
        try {
            res = upstream.send(channel, upstreamAdapter, upstreamModel,
                    json.writeValueAsBytes(outgoingBody), stream, null);
        } catch (IOException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
            CallOutcome.Failure failure = ChannelExecutionSupport.classifyIoFailure(e);
            if (!directChannel) {
                health.record(CallOutcome.failed(channel.id(), failure, e.toString(), lat));
            }
            String errText = e.getMessage() != null && !e.getMessage().isBlank() ? e.toString() : failure.name();
            recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, 0, lat, errText);
            String msg = failure == CallOutcome.Failure.TIMEOUT
                    ? "上游请求超时：" + errText
                    : "无法连接上游渠道「" + channel.name() + "」：" + errText;
            FailureDetail detail = new FailureDetail(502, "upstream_connection_error", msg, errText,
                    errorResponseSnapshot(502, traceIdStr, errText, List.of()), channel, upstreamModel, null, CanonicalUsage.EMPTY);
            return directChannel ? new ChannelOutcome.TerminalFailure(detail) : new ChannelOutcome.FailoverFailure(detail);
        } catch (InterruptedException e) {
            if (!directChannel) health.release(channel.id());
            Thread.currentThread().interrupt();
            String msg = "上游请求被中断";
            FailureDetail detail = new FailureDetail(502, "upstream_interrupted", msg, e.toString(),
                    errorResponseSnapshot(502, traceIdStr, msg, List.of()), channel, upstreamModel, null, CanonicalUsage.EMPTY);
            return new ChannelOutcome.TerminalFailure(detail);
        } catch (RuntimeException e) {
            if (!directChannel) health.release(channel.id());
            throw e;
        }

        int status = res.status();
        Map<String, String> responseHeaders = sanitizeResponseHeaders(res.headers(), traceIdStr,
                stream ? "text/event-stream; charset=utf-8" : "application/json");

        if (status >= 400) {
            return handlePassthroughHttpError(
                    res, status, responseHeaders, upstreamAdapter, channel, upstreamModel,
                    directChannel, attemptStart, attemptInfos, domainAttempts);
        }

        if (!stream) {
            return handlePassthroughNonStream(
                    res, status, responseHeaders, overallStartNanos, ingressAdapter, upstreamAdapter,
                    channel, canonicalModel, upstreamModel, directChannel, attemptStart, attemptInfos, domainAttempts);
        }

        return handlePassthroughStream(
                res, status, responseHeaders, overallStartNanos, ingressAdapter, upstreamAdapter,
                channel, canonicalModel, upstreamModel, directChannel, attemptStart, attemptInfos, domainAttempts, sink);
    }

    private ChannelOutcome handlePassthroughHttpError(UpstreamResponse res,
                                                      int status,
                                                      Map<String, String> responseHeaders,
                                                      ProtocolAdapter upstreamAdapter,
                                                      Channel channel,
                                                      String upstreamModel,
                                                      boolean directChannel,
                                                      long attemptStart,
                                                      List<AttemptInfo> attemptInfos,
                                                      List<Attempt> domainAttempts) {
        byte[] errBytes;
        InputStream in = res.body();
        try {
            errBytes = ResponseStreamer.readAll(in);
        } catch (UpstreamStreamException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
            if (!directChannel) {
                health.record(CallOutcome.failed(channel.id(), ChannelExecutionSupport.classifyStreamFailure(e), e.getMessage(), lat));
            }
            recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, status, lat, e.getMessage());
            FailureDetail detail = new FailureDetail(status, "upstream_error",
                    "读取上游错误响应失败：" + e.getMessage(), e.getMessage(),
                    new ResponseInfo(status, responseHeaders, textNode(e.getMessage()), List.of()),
                    channel, upstreamModel, null, CanonicalUsage.EMPTY);
            return directChannel ? new ChannelOutcome.TerminalFailure(detail) : new ChannelOutcome.FailoverFailure(detail);
        } finally {
            closeQuietly(in);
        }

        Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
        String rawText = new String(errBytes, StandardCharsets.UTF_8);
        String snippet = ResponseStreamer.snippet(errBytes);
        String extracted = upstreamAdapter.extractErrorMessage(errBytes);
        Duration retryAfter = RetryAfter.parse(res.header("retry-after"), Instant.now());
        ChannelExecutionSupport.HttpErrorDisposition disp = ChannelExecutionSupport.recordHttpError(
                health, channel.id(), status, snippet, retryAfter, lat, !directChannel);

        recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, status, lat, snippet);
        ResponseInfo errResp = new ResponseInfo(status, responseHeaders, parseJsonOrText(rawText), List.of());
        FailureDetail detail = new FailureDetail(status, "upstream_error", extracted, rawText,
                errResp, channel, upstreamModel, null, CanonicalUsage.EMPTY);
        return disp.shouldFailover()
                ? new ChannelOutcome.FailoverFailure(detail)
                : new ChannelOutcome.TerminalFailure(detail);
    }

    private ChannelOutcome handlePassthroughNonStream(UpstreamResponse res,
                                                      int status,
                                                      Map<String, String> responseHeaders,
                                                      long overallStartNanos,
                                                      ProtocolAdapter ingressAdapter,
                                                      ProtocolAdapter upstreamAdapter,
                                                      Channel channel,
                                                      String canonicalModel,
                                                      String upstreamModel,
                                                      boolean directChannel,
                                                      long attemptStart,
                                                      List<AttemptInfo> attemptInfos,
                                                      List<Attempt> domainAttempts) {
        byte[] bodyBytes;
        InputStream in = res.body();
        try {
            bodyBytes = ResponseStreamer.readAll(in);
        } catch (UpstreamStreamException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
            if (!directChannel) {
                health.record(CallOutcome.failed(channel.id(), ChannelExecutionSupport.classifyStreamFailure(e), e.getMessage(), lat));
            }
            recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, status, lat, e.getMessage());
            FailureDetail detail = new FailureDetail(502, "upstream_stream_error",
                    "读取上游响应失败：" + e.getMessage(), e.getMessage(),
                    new ResponseInfo(status, responseHeaders, textNode(e.getMessage()), List.of()),
                    channel, upstreamModel, null, CanonicalUsage.EMPTY);
            return directChannel ? new ChannelOutcome.TerminalFailure(detail) : new ChannelOutcome.FailoverFailure(detail);
        } finally {
            closeQuietly(in);
        }

        Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
        int ttftMs = (int) ChannelExecutionSupport.elapsedMs(overallStartNanos);
        if (!directChannel) {
            health.record(CallOutcome.response(channel.id(), status, null, null, lat));
        }
        recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, status, lat, null);

        String rawText = new String(bodyBytes, StandardCharsets.UTF_8);
        JsonNode bodyNode = parseJsonOrText(rawText);
        CanonicalResponse canonical = bodyNode.isObject()
                ? ingressAdapter.decodeResponse(bodyNode, canonicalModel)
                : new CanonicalResponse("", canonicalModel, List.of(new ContentPart.TextPart(rawText)),
                        StopReason.STOP, CanonicalUsage.EMPTY);

        AssistantInfo assistant = extractAssistantInfo(canonical, ingressAdapter, bodyNode);
        ResponseInfo responseInfo = new ResponseInfo(status, responseHeaders, bodyNode, List.of());
        return new ChannelOutcome.Succeeded(responseInfo, canonical.usage(), assistant, ttftMs);
    }

    private ChannelOutcome handlePassthroughStream(UpstreamResponse res,
                                                   int status,
                                                   Map<String, String> responseHeaders,
                                                   long overallStartNanos,
                                                   ProtocolAdapter ingressAdapter,
                                                   ProtocolAdapter upstreamAdapter,
                                                   Channel channel,
                                                   String canonicalModel,
                                                   String upstreamModel,
                                                   boolean directChannel,
                                                   long attemptStart,
                                                   List<AttemptInfo> attemptInfos,
                                                   List<Attempt> domainAttempts,
                                                   EventSink sink) throws ClientDisconnectedException {
        PlaygroundStreamAccumulator acc = new PlaygroundStreamAccumulator(canonicalModel, ingressAdapter, json);
        StreamDecoder decoder = ingressAdapter.newStreamDecoder(canonicalModel);
        List<SseEvent> rawEvents = new ArrayList<>();
        AtomicInteger sseIndex = new AtomicInteger(0);
        AtomicReference<Integer> ttftRef = new AtomicReference<>(null);

        InputStream in = res.body();
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String currentEvent = null;
            StringBuilder dataBuf = new StringBuilder();
            String line;
            while ((line = readStreamLine(reader)) != null) {
                if (line.isEmpty()) {
                    if (!dataBuf.isEmpty()) {
                        dispatchPassthroughSseEvent(
                                currentEvent, dataBuf.toString(), overallStartNanos,
                                ttftRef, sseIndex, rawEvents, decoder, acc, sink);
                        dataBuf.setLength(0);
                        currentEvent = null;
                    }
                    continue;
                }
                if (line.startsWith(":")) continue;
                if (line.startsWith("event:")) {
                    currentEvent = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    String part = line.substring(5);
                    if (part.startsWith(" ")) part = part.substring(1);
                    if (!dataBuf.isEmpty()) dataBuf.append('\n');
                    dataBuf.append(part);
                }
            }
            if (!dataBuf.isEmpty()) {
                dispatchPassthroughSseEvent(
                        currentEvent, dataBuf.toString(), overallStartNanos,
                        ttftRef, sseIndex, rawEvents, decoder, acc, sink);
            }
            for (CanonicalStreamEvent ev : decoder.finish()) {
                acc.accept(ev);
            }

            Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
            if (!directChannel) {
                health.record(CallOutcome.response(channel.id(), status, null, null, lat));
            }
            recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, status, lat, null);

            CanonicalResponse merged = acc.toCanonicalResponse();
            ObjectNode mergedBody = ingressAdapter.encodeResponse(merged);
            ResponseInfo responseInfo = new ResponseInfo(status, responseHeaders, mergedBody, List.copyOf(rawEvents));
            return new ChannelOutcome.Succeeded(responseInfo, acc.usage(), acc.toAssistantInfo(), ttftRef.get());
        } catch (UpstreamStreamException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
            if (!directChannel) {
                health.record(CallOutcome.failed(channel.id(), ChannelExecutionSupport.classifyStreamFailure(e), e.getMessage(), lat));
            }
            recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, status, lat, e.getMessage());
            FailureDetail detail = new FailureDetail(502, "upstream_stream_error",
                    "上游流式传输中断：" + e.getMessage(), e.getMessage(),
                    new ResponseInfo(status, responseHeaders, textNode(e.getMessage()), List.copyOf(rawEvents)),
                    channel, upstreamModel, ttftRef.get(), acc.usage());
            return new ChannelOutcome.TerminalFailure(detail);
        } catch (ClientDisconnectedException | RuntimeException e) {
            if (!directChannel) health.release(channel.id());
            throw e;
        } finally {
            closeQuietly(in);
        }
    }

    private void dispatchPassthroughSseEvent(String eventName,
                                             String dataStr,
                                             long overallStartNanos,
                                             AtomicReference<Integer> ttftRef,
                                             AtomicInteger sseIndex,
                                             List<SseEvent> rawEvents,
                                             StreamDecoder decoder,
                                             PlaygroundStreamAccumulator acc,
                                             EventSink sink) throws ClientDisconnectedException {
        long elapsed = ChannelExecutionSupport.elapsedMs(overallStartNanos);
        ttftRef.compareAndSet(null, (int) elapsed);
        SseEvent sseEvent = new SseEvent(sseIndex.incrementAndGet(), elapsed, eventName, dataStr);
        rawEvents.add(sseEvent);

        StringBuilder frameText = new StringBuilder();
        StringBuilder frameReasoning = new StringBuilder();
        if (!"[DONE]".equals(dataStr.trim())) {
            try {
                JsonNode node = json.readTree(dataStr);
                if (node != null && node.isObject()) {
                    acc.captureNativeFinishReason(node);
                    for (CanonicalStreamEvent ev : decoder.decode(node)) {
                        acc.accept(ev);
                        if (ev instanceof CanonicalStreamEvent.TextDelta(String text)) {
                            frameText.append(text);
                        } else if (ev instanceof CanonicalStreamEvent.ReasoningDelta(String text)) {
                            frameReasoning.append(text);
                        }
                    }
                }
            } catch (JacksonException ignored) {
                // 非 JSON 数据帧仅记录原始 SSE，不中断流
            }
        }
        sink.onChunk(new ChunkEvent(frameText.toString(), frameReasoning.toString(), sseEvent));
    }

    // ---------- 跨协议官方 SDK 路径 ----------

    private ChannelOutcome executeSdk(String traceIdStr,
                                      long overallStartNanos,
                                      ProtocolAdapter ingressAdapter,
                                      ProtocolAdapter upstreamAdapter,
                                      Channel channel,
                                      String canonicalModel,
                                      String upstreamModel,
                                      CanonicalRequest decodedIr,
                                      boolean stream,
                                      boolean directChannel,
                                      List<AttemptInfo> attemptInfos,
                                      List<Attempt> domainAttempts,
                                      AtomicReference<TracePrefixSnapshot> prefixSnapshotRef,
                                      EventSink sink) throws ClientDisconnectedException {
        long attemptStart = System.nanoTime();
        VendorSdkExecutor sdk = sdkRegistry.require(upstreamAdapter.protocol());
        CanonicalRequest upstreamRequest = decodedIr.withModel(upstreamModel);
        prefixSnapshotRef.set(traceDiagnostics.captureUpstream(upstreamAdapter, upstreamRequest));

        if (!stream) {
            try {
                CanonicalResponse canonicalRes = sdk.complete(channel, upstreamRequest, null);
                Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
                int ttftMs = (int) ChannelExecutionSupport.elapsedMs(overallStartNanos);
                if (!directChannel) {
                    health.record(CallOutcome.response(channel.id(), 200, null, null, lat));
                }
                recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, 200, lat, null);

                CanonicalResponse externalRes = new CanonicalResponse(
                        canonicalRes.id(), canonicalModel, canonicalRes.content(),
                        canonicalRes.stopReason(), canonicalRes.usage());
                ObjectNode encoded = ingressAdapter.encodeResponse(externalRes);
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("content-type", "application/json");
                headers.put("x-trace-id", traceIdStr);
                ResponseInfo responseInfo = new ResponseInfo(200, headers, encoded, List.of());
                AssistantInfo assistant = extractAssistantInfo(externalRes, ingressAdapter, encoded);
                return new ChannelOutcome.Succeeded(responseInfo, externalRes.usage(), assistant, ttftMs);
            } catch (SdkInvocationException e) {
                return handleSdkException(traceIdStr, ingressAdapter, upstreamAdapter, channel, upstreamModel,
                        directChannel, e, attemptStart, attemptInfos, domainAttempts);
            } catch (RuntimeException e) {
                if (!directChannel) health.release(channel.id());
                throw e;
            }
        }

        // 跨协议流式 SDK
        PlaygroundStreamAccumulator acc = new PlaygroundStreamAccumulator(canonicalModel, ingressAdapter, json);
        StreamEncoder encoder = ingressAdapter.newStreamEncoder(canonicalModel);
        List<SseEvent> rawEvents = new ArrayList<>();
        AtomicInteger sseIndex = new AtomicInteger(0);
        AtomicReference<Integer> ttftRef = new AtomicReference<>(null);

        try {
            sdk.stream(channel, upstreamRequest, null, event -> {
                acc.accept(event);
                String pendingText = event instanceof CanonicalStreamEvent.TextDelta(String text) ? text : "";
                String pendingReasoning = event instanceof CanonicalStreamEvent.ReasoningDelta(String text) ? text : "";
                List<String> frames = encoder.encode(event);
                emitEncodedFrames(frames, pendingText, pendingReasoning, overallStartNanos, ttftRef, sseIndex, rawEvents, sink);
            });
            emitEncodedFrames(encoder.finish(), "", "", overallStartNanos, ttftRef, sseIndex, rawEvents, sink);

            Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
            if (!directChannel) {
                health.record(CallOutcome.response(channel.id(), 200, null, null, lat));
            }
            recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, 200, lat, null);

            CanonicalResponse merged = acc.toCanonicalResponse();
            ObjectNode mergedBody = ingressAdapter.encodeResponse(merged);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("content-type", "text/event-stream; charset=utf-8");
            headers.put("x-trace-id", traceIdStr);
            ResponseInfo responseInfo = new ResponseInfo(200, headers, mergedBody, List.copyOf(rawEvents));
            return new ChannelOutcome.Succeeded(responseInfo, acc.usage(), acc.toAssistantInfo(), ttftRef.get());
        } catch (ClientDisconnectedException | RuntimeException e) {
            if (!directChannel) health.release(channel.id());
            throw e;
        } catch (SdkInvocationException e) {
            if (!rawEvents.isEmpty()) {
                Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
                if (!directChannel) {
                    health.record(CallOutcome.failed(channel.id(), CallOutcome.Failure.STREAM_BROKEN, e.getMessage(), lat));
                }
                recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, 200, lat, e.getMessage());
                Map<String, String> headers = Map.of("content-type", "text/event-stream; charset=utf-8", "x-trace-id", traceIdStr);
                FailureDetail detail = new FailureDetail(502, "upstream_stream_error",
                        "上游流式传输中断：" + e.getMessage(), e.errorBody().isBlank() ? e.getMessage() : e.errorBody(),
                        new ResponseInfo(200, headers, textNode(e.getMessage()), List.copyOf(rawEvents)),
                        channel, upstreamModel, ttftRef.get(), acc.usage());
                return new ChannelOutcome.TerminalFailure(detail);
            }
            return handleSdkException(traceIdStr, ingressAdapter, upstreamAdapter, channel, upstreamModel,
                    directChannel, e, attemptStart, attemptInfos, domainAttempts);
        } catch (IOException e) {
            Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
            if (!directChannel) {
                health.record(CallOutcome.failed(channel.id(), CallOutcome.Failure.STREAM_BROKEN, e.getMessage(), lat));
            }
            recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, 0, lat, e.toString());
            FailureDetail detail = new FailureDetail(502, "upstream_stream_error",
                    "上游流式 IO 异常：" + e.getMessage(), e.toString(),
                    errorResponseSnapshot(502, traceIdStr, e.toString(), List.copyOf(rawEvents)),
                    channel, upstreamModel, ttftRef.get(), acc.usage());
            return (!directChannel && rawEvents.isEmpty())
                    ? new ChannelOutcome.FailoverFailure(detail)
                    : new ChannelOutcome.TerminalFailure(detail);
        }
    }

    private void emitEncodedFrames(List<String> frames,
                                   String pendingText,
                                   String pendingReasoning,
                                   long overallStartNanos,
                                   AtomicReference<Integer> ttftRef,
                                   AtomicInteger sseIndex,
                                   List<SseEvent> rawEvents,
                                   EventSink sink) throws ClientDisconnectedException {
        if (frames == null || frames.isEmpty()) return;
        List<String> nonEmpty = frames.stream().filter(f -> f != null && !f.isEmpty()).toList();
        for (int i = 0; i < nonEmpty.size(); i++) {
            long elapsed = ChannelExecutionSupport.elapsedMs(overallStartNanos);
            ttftRef.compareAndSet(null, (int) elapsed);
            ParsedSseFrame parsed = PlaygroundStreamAccumulator.parseEncodedSseFrame(nonEmpty.get(i));
            SseEvent sseEvent = new SseEvent(sseIndex.incrementAndGet(), elapsed, parsed.event(), parsed.data());
            rawEvents.add(sseEvent);
            boolean isLast = i == nonEmpty.size() - 1;
            sink.onChunk(new ChunkEvent(isLast ? pendingText : "", isLast ? pendingReasoning : "", sseEvent));
        }
    }

    private ChannelOutcome handleSdkException(String traceIdStr,
                                              ProtocolAdapter ingressAdapter,
                                              ProtocolAdapter upstreamAdapter,
                                              Channel channel,
                                              String upstreamModel,
                                              boolean directChannel,
                                              SdkInvocationException e,
                                              long attemptStart,
                                              List<AttemptInfo> attemptInfos,
                                              List<Attempt> domainAttempts) {
        Duration lat = ChannelExecutionSupport.elapsedSince(attemptStart);
        if (!e.isHttpError()) {
            CallOutcome.Failure failure = e.failure() != null ? e.failure() : CallOutcome.Failure.CONNECT;
            if (!directChannel) {
                health.record(CallOutcome.failed(channel.id(), failure, e.getMessage(), lat));
            }
            recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, 0, lat, e.getMessage());
            String msg = failure == CallOutcome.Failure.TIMEOUT
                    ? "上游 SDK 请求超时：" + e.getMessage()
                    : "无法连接上游渠道「" + channel.name() + "」：" + e.getMessage();
            FailureDetail detail = new FailureDetail(502, "upstream_connection_error", msg, e.getMessage(),
                    errorResponseSnapshot(502, traceIdStr, e.getMessage(), List.of()),
                    channel, upstreamModel, null, CanonicalUsage.EMPTY);
            return directChannel ? new ChannelOutcome.TerminalFailure(detail) : new ChannelOutcome.FailoverFailure(detail);
        }

        int status = e.statusCode();
        String rawBody = e.errorBody();
        String extracted = upstreamAdapter.extractErrorMessage(rawBody.getBytes(StandardCharsets.UTF_8));
        ChannelExecutionSupport.HttpErrorDisposition disp = ChannelExecutionSupport.recordHttpError(
                health, channel.id(), status, rawBody, e.retryAfter(), lat, !directChannel);

        recordAttempt(attemptInfos, domainAttempts, channel, upstreamAdapter, upstreamModel, status, lat, rawBody);
        ResponseInfo errResp = errorResponseSnapshot(status, traceIdStr,
                ingressAdapter.errorBody("upstream_error", extracted), List.of());
        FailureDetail detail = new FailureDetail(status, "upstream_error", extracted,
                rawBody.isBlank() ? extracted : rawBody, errResp, channel, upstreamModel, null, CanonicalUsage.EMPTY);
        return disp.shouldFailover()
                ? new ChannelOutcome.FailoverFailure(detail)
                : new ChannelOutcome.TerminalFailure(detail);
    }

    // ---------- IR 构造、用量计费与 Trace 落库 ----------

    private static CanonicalRequest toCanonicalRequest(String model, PlaygroundChatRequest req, boolean stream) {
        List<CanonicalMessage> systemMessages = new ArrayList<>();
        if (req.systemPrompt() != null && !req.systemPrompt().isBlank()) {
            systemMessages.add(new CanonicalMessage(
                    CanonicalMessage.Role.SYSTEM,
                    List.of(new ContentPart.TextPart(req.systemPrompt()))));
        }
        List<CanonicalMessage> messages = new ArrayList<>(req.messages().size());
        for (PlaygroundChatRequest.Message m : req.messages()) {
            CanonicalMessage.Role role = "assistant".equalsIgnoreCase(m.role().trim())
                    ? CanonicalMessage.Role.ASSISTANT : CanonicalMessage.Role.USER;
            messages.add(new CanonicalMessage(role, List.of(new ContentPart.TextPart(m.content()))));
        }
        return new CanonicalRequest(
                model, stream, systemMessages, messages, List.of(), null,
                req.temperature(), null, req.maxTokens(), List.of(), Map.of());
    }

    /** 构造跨轮次稳定的会话前缀（不受 Anthropic cache_control 断点移动影响，保证多轮命中同一渠道以最大化缓存命中）。 */
    private static String buildConvPrefix(PlaygroundChatRequest req) {
        String sys = req.systemPrompt() == null ? "" : req.systemPrompt();
        String first = req.messages().isEmpty() ? ""
                : req.messages().getFirst().role().trim().toLowerCase(Locale.ROOT) + ":" + req.messages().getFirst().content();
        return sys + "\n" + first;
    }

    private UsageInfo buildUsageInfo(CanonicalUsage cu, String canonicalModel, Instant startedAt,
                                     BigDecimal channelMultiplier) {
        CanonicalUsage u = cu == null ? CanonicalUsage.EMPTY : cu;
        long uncachedInput = Math.max(0, u.inputTokens());
        long output = Math.max(0, u.outputTokens());
        long cacheRead = Math.max(0, u.cacheReadTokens());
        long cacheCreation = Math.max(0, u.cacheWriteTokens());
        long reasoning = Math.max(0, u.reasoningTokens());
        long totalInput = uncachedInput + cacheRead + cacheCreation;
        double hitRate = totalInput > 0
                ? Math.round(((double) cacheRead / (double) totalInput) * 1_000_000d) / 1_000_000d
                : 0.0d;

        Usage domainUsage = new Usage();
        domainUsage.input = uncachedInput;
        domainUsage.output = output;
        domainUsage.cacheRead = cacheRead;
        domainUsage.cacheWrite = cacheCreation;

        BigDecimal multiplier = channelMultiplier == null ? BigDecimal.ONE : channelMultiplier;
        BigDecimal costUsd = catalog.price(canonicalModel)
                .map(price -> pricing.cost(price, multiplier, domainUsage, startedAt))
                .orElse(BigDecimal.ZERO);

        return new UsageInfo(
                uncachedInput, output, cacheRead, cacheCreation, reasoning,
                uncachedInput, totalInput, hitRate, costUsd);
    }

    private boolean saveTrace(UUID traceId,
                              String protocol,
                              String model,
                              String requestedModel,
                              boolean stream,
                              Long channelId,
                              String upstreamModel,
                              Integer statusCode,
                              String error,
                              List<Attempt> attempts,
                              Integer ttftMs,
                              long durationMs,
                              CanonicalUsage usage,
                              BigDecimal cost,
                              TracePrefixSnapshot prefixSnapshot,
                              String fallbackFromModel,
                              String fallbackReason) {
        if (requestLogs == null) return false;
        CanonicalUsage u = usage == null ? CanonicalUsage.EMPTY : usage;
        TracePrefixSnapshot snap = prefixSnapshot == null ? TracePrefixSnapshot.EMPTY : prefixSnapshot;
        try {
            RequestLog record = new RequestLog(
                    traceId, null, 0L, 0L, protocol, model, requestedModel, stream,
                    channelId, upstreamModel, statusCode, error, List.copyOf(attempts),
                    ttftMs, Math.clamp(durationMs, 0, Integer.MAX_VALUE),
                    Math.max(0, u.inputTokens()), Math.max(0, u.outputTokens()),
                    Math.max(0, u.cacheReadTokens()), Math.max(0, u.cacheWriteTokens()),
                    cost == null ? BigDecimal.ZERO : cost,
                    snap.systemHash(), snap.prefixHash(), snap.messageCount(), snap.requestPreview(),
                    fallbackFromModel, fallbackReason, "Playground");
            requestLogs.save(RequestLogEntity.of(record));
            return true;
        } catch (RuntimeException e) {
            log.warn("failed to persist playground trace {}: {}", traceId, e.getMessage());
            return false;
        }
    }

    private static void recordAttempt(List<AttemptInfo> attemptInfos,
                                      List<Attempt> domainAttempts,
                                      Channel channel,
                                      ProtocolAdapter upstreamAdapter,
                                      String upstreamModel,
                                      int status,
                                      Duration latency,
                                      String error) {
        long ms = latency.toMillis();
        attemptInfos.add(new AttemptInfo(channel.id(), channel.name(), upstreamAdapter.id(), upstreamModel, status, ms, error));
        domainAttempts.add(new Attempt(channel.id(), status, error, ms));
    }

    private static Map<String, String> sanitizeResponseHeaders(HttpHeaders headers, String traceId, String fallbackContentType) {
        Map<String, String> out = new LinkedHashMap<>();
        if (headers != null) {
            for (Map.Entry<String, List<String>> e : headers.map().entrySet()) {
                String key = e.getKey() == null ? "" : e.getKey().toLowerCase(Locale.ROOT);
                if (key.isEmpty() || SENSITIVE_RESPONSE_HEADERS.contains(key)) continue;
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    out.put(key, String.join(", ", e.getValue()));
                }
            }
        }
        out.putIfAbsent("content-type", fallbackContentType);
        out.put("x-trace-id", traceId);
        return out;
    }

    private ResponseInfo errorResponseSnapshot(int status, String traceId, String rawBody, List<SseEvent> sseEvents) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("content-type", "application/json");
        headers.put("x-trace-id", traceId);
        return new ResponseInfo(status, headers, parseJsonOrText(rawBody), sseEvents);
    }

    private JsonNode parseJsonOrText(String raw) {
        if (raw == null || raw.isBlank()) return JsonNodeFactory.instance.nullNode();
        try {
            return json.readTree(raw);
        } catch (JacksonException ignored) {
            return JsonNodeFactory.instance.stringNode(raw);
        }
    }

    private static JsonNode textNode(String text) {
        return text == null ? JsonNodeFactory.instance.nullNode() : JsonNodeFactory.instance.stringNode(text);
    }

    private static AssistantInfo extractAssistantInfo(CanonicalResponse res, ProtocolAdapter ingressAdapter, JsonNode rawNode) {
        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        for (ContentPart part : res.content()) {
            if (part instanceof ContentPart.TextPart(String text)) content.append(text);
            else if (part instanceof ContentPart.ReasoningPart(String text)) reasoning.append(text);
        }
        String finishReason = ingressAdapter.extractNativeFinishReason(rawNode);
        if (finishReason == null || finishReason.isEmpty()) {
            finishReason = ingressAdapter.formatStopReason(res.stopReason());
        }
        return new AssistantInfo(content.toString(), reasoning.isEmpty() ? null : reasoning.toString(), finishReason);
    }

    private static ErrorResult simpleError(String message, String traceId, long startNanos) {
        Map<String, String> headers = Map.of("content-type", "application/json", "x-trace-id", traceId);
        return new ErrorResult(true, 400, "invalid_request", message, message, traceId, false, null,
                new ResponseInfo(400, headers, JsonNodeFactory.instance.objectNode().put("error", message), List.of()),
                emptyRouting(List.of()), new TimingInfo(null, ChannelExecutionSupport.elapsedMs(startNanos)));
    }

    private static RoutingInfo emptyRouting(List<AttemptInfo> attempts) {
        return new RoutingInfo(null, null, null, null, false, Math.max(0, attempts.size() - 1), List.copyOf(attempts));
    }

    private static boolean hasProxy(Channel channel) {
        return channel != null && channel.proxyUrl() != null && !channel.proxyUrl().isBlank();
    }

    private static String readStreamLine(BufferedReader reader) throws UpstreamStreamException {
        try {
            return reader.readLine();
        } catch (IOException e) {
            throw new UpstreamStreamException(e);
        }
    }

    private static String truncate(String s) {
        if (s == null || s.length() <= MAX_ERROR_STORAGE_LEN) return s;
        return s.substring(0, MAX_ERROR_STORAGE_LEN);
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) return;
        try {
            in.close();
        } catch (IOException ignored) {
            // ignore close error
        }
    }

    private static void emitDoneQuietly(EventSink sink, DoneResult done) {
        try {
            sink.onDone(done);
        } catch (ClientDisconnectedException ignored) {
            // 客户端在收尾前断开，trace 已写完
        }
    }

    private static void emitErrorQuietly(EventSink sink, ErrorResult err) {
        try {
            sink.onError(err);
        } catch (ClientDisconnectedException ignored) {
            // 客户端已断开
        }
    }

    // ---------- 内部结果模型与输出抽象 ----------

    private record FailureDetail(
            int status,
            String errorType,
            String message,
            String rawError,
            ResponseInfo response,
            Channel channel,
            String upstreamModel,
            Integer ttftMs,
            CanonicalUsage partialUsage) {}

    private sealed interface ChannelOutcome {
        record Succeeded(ResponseInfo response, CanonicalUsage usage, AssistantInfo assistant, Integer ttftMs)
                implements ChannelOutcome {}

        record FailoverFailure(FailureDetail detail) implements ChannelOutcome {}

        record TerminalFailure(FailureDetail detail) implements ChannelOutcome {}
    }

    interface EventSink {
        void onMeta(MetaEvent meta) throws ClientDisconnectedException;

        void onChunk(ChunkEvent chunk) throws ClientDisconnectedException;

        void onDone(DoneResult done) throws ClientDisconnectedException;

        void onError(ErrorResult error) throws ClientDisconnectedException;
    }
}
