package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.SessionDetailView;
import com.lynn.gateway.audit.AdminAuditService;
import com.lynn.gateway.cluster.ClusterBroadcaster;
import com.lynn.gateway.cluster.ClusterEvent;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.domain.SessionPage;
import com.lynn.gateway.domain.SessionSummary;
import com.lynn.gateway.domain.TraceHeaderSettings;
import com.lynn.gateway.entity.RequestLogEntity;
import com.lynn.gateway.entity.TraceHeaderSettingsEntity;
import com.lynn.gateway.observability.SessionHeaderExtractor;
import com.lynn.gateway.observability.StoredTraceHeaderSettings;
import com.lynn.gateway.repository.AnalyticsRepository;
import com.lynn.gateway.repository.RequestLogRepository;
import com.lynn.gateway.repository.TraceHeaderSettingsRepository;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ReAct Agent 会话归类与回溯服务：
 * <ul>
 *   <li>按自定义 Session ID 分页聚合列表（轮次、耗时、缓存命中、费用、错误与降级统计）</li>
 *   <li>按时间正序回溯单个 Session 内的每一次对话请求（含请求快照、响应/Tool Call 预览与自定义标签）</li>
 *   <li>管理自定义 Header 提取规则与 Session 亲和路由开关，保存后立即本地生效并集群广播</li>
 * </ul>
 */
@Service
public class SessionAdminService {
    static final int MAX_PAGE_SIZE = 200;
    static final int MAX_DETAIL_TURNS = 500;

    private final AnalyticsRepository analytics;
    private final RequestLogRepository logRepo;
    private final TraceHeaderSettingsRepository headerRepo;
    private final StoredTraceHeaderSettings storedHeaders;
    private final ClusterBroadcaster broadcaster;
    private final AdminAuditService audit;

    @Autowired
    public SessionAdminService(AnalyticsRepository analytics,
                               RequestLogRepository logRepo,
                               TraceHeaderSettingsRepository headerRepo,
                               StoredTraceHeaderSettings storedHeaders,
                               ClusterBroadcaster broadcaster,
                               AdminAuditService audit) {
        this.analytics = analytics;
        this.logRepo = logRepo;
        this.headerRepo = headerRepo;
        this.storedHeaders = storedHeaders;
        this.broadcaster = broadcaster;
        this.audit = audit == null ? AdminAuditService.NOOP : audit;
    }

    @Transactional(readOnly = true)
    public SessionPage list(String search, Long userId, Long apiKeyId, String model,
                            String tagKey, String tagValue, OffsetDateTime from, OffsetDateTime to,
                            int page, int size) {
        int pageNum = Math.max(1, page);
        int pageSize = Math.clamp(size, 1, MAX_PAGE_SIZE);
        return analytics.sessions(search, userId, apiKeyId, model, tagKey, tagValue, from, to, pageNum, pageSize);
    }

    /** 拉取单个 Session 的聚合摘要与按时间正序排列的全部对话轮次（最多 500 轮）。 */
    @Transactional(readOnly = true)
    public SessionDetailView detail(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw GatewayException.badRequest("sessionId 不能为空");
        }
        String cleanId = sessionId.trim();
        SessionSummary summary = analytics.sessionSummary(cleanId);
        if (summary == null) {
            throw GatewayException.notFound("session " + cleanId + " not found");
        }
        List<RequestLogEntity> entities = logRepo.findBySessionIdOrderByCreatedAtAscTraceIdAsc(
                cleanId, PageRequest.of(0, MAX_DETAIL_TURNS + 1));
        boolean truncated = entities.size() > MAX_DETAIL_TURNS;
        List<RequestLog> turns = entities.stream()
                .limit(MAX_DETAIL_TURNS)
                .map(RequestLogEntity::toLog)
                .toList();

        // 合并该 Session 各轮出现过的全部自定义标签（后出现的同名标签覆盖先前的），方便页头展示完整上下文
        Map<String, String> mergedTags = new LinkedHashMap<>();
        for (RequestLog turn : turns) {
            if (turn.customHeaders() != null) {
                mergedTags.putAll(turn.customHeaders());
            }
        }
        SessionSummary enriched = mergedTags.isEmpty()
                ? summary
                : new SessionSummary(
                        summary.sessionId(), summary.turns(), summary.errors(), summary.fallbackCount(),
                        summary.userId(), summary.apiKeyId(), summary.clientApp(), summary.models(),
                        Map.copyOf(mergedTags), summary.firstAt(), summary.lastAt(),
                        summary.totalDurationMs(), summary.inputTokens(), summary.outputTokens(),
                        summary.cacheReadTokens(), summary.cacheWriteTokens(), summary.cacheHitRate(),
                        summary.totalCost());

        return new SessionDetailView(enriched, turns, truncated);
    }

    @Transactional(readOnly = true)
    public TraceHeaderSettings settings() {
        return storedHeaders.current();
    }

    @Transactional
    public TraceHeaderSettings updateSettings(TraceHeaderSettings req) {
        TraceHeaderSettings normalized = SessionHeaderExtractor.validateAndNormalize(req);
        TraceHeaderSettings before = storedHeaders.current();
        TraceHeaderSettingsEntity entity = headerRepo.findById(TraceHeaderSettingsEntity.ID)
                .orElseGet(TraceHeaderSettingsEntity::defaults);
        entity.update(normalized);
        headerRepo.save(entity);
        storedHeaders.reload();
        broadcaster.publish(ClusterEvent.TRACE_HEADERS);
        audit.record("trace_headers.update", "trace_headers", "global",
                "更新自定义 Session Header 与标签提取策略", before, normalized);
        return normalized;
    }
}
