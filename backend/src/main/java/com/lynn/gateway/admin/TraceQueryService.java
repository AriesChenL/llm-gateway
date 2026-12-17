package com.lynn.gateway.admin;

import static com.lynn.gateway.repository.RequestLogFilters.apiKeyId;
import static com.lynn.gateway.repository.RequestLogFilters.channelId;
import static com.lynn.gateway.repository.RequestLogFilters.clientApp;
import static com.lynn.gateway.repository.RequestLogFilters.createdBefore;
import static com.lynn.gateway.repository.RequestLogFilters.createdFrom;
import static com.lynn.gateway.repository.RequestLogFilters.model;
import static com.lynn.gateway.repository.RequestLogFilters.prefixHash;
import static com.lynn.gateway.repository.RequestLogFilters.sessionId;
import static com.lynn.gateway.repository.RequestLogFilters.status;
import static com.lynn.gateway.repository.RequestLogFilters.traceId;
import static com.lynn.gateway.repository.RequestLogFilters.userId;


import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.ChannelModelStats;
import com.lynn.gateway.domain.LogPage;
import com.lynn.gateway.entity.RequestLogEntity;
import com.lynn.gateway.repository.RequestLogRepository;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 请求 trace 的查询；每次查询都限制条数或时间范围，保证开销可控。 */
@Service
public class TraceQueryService {
    static final int MAX_PAGE = 500;
    static final int MAX_HOURS = 24 * 90;
    private static final Sort NEWEST_FIRST = Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("traceId"));

    private final RequestLogRepository logs;

    public TraceQueryService(RequestLogRepository logs) {
        this.logs = logs;
    }

    /** 按时间倒序分页查询；页码从 1 开始，附带总条数供常规翻页使用。 */
    @Transactional(readOnly = true)
    public LogPage find(LogFilter f, int page, int size) {
        if (f.status() != null && !f.status().isBlank() && !f.status().matches("ok|error|\\d{3}")) {
            throw GatewayException.badRequest("status must be ok, error or a 3-digit status code");
        }
        Specification<RequestLogEntity> spec = Specification.allOf(
                traceId(f.traceId()), userId(f.userId()), apiKeyId(f.apiKeyId()), channelId(f.channelId()),
                model(f.model()), status(f.status()), prefixHash(f.prefixHash()), clientApp(f.clientApp()),
                sessionId(f.sessionId()), createdFrom(f.from()), createdBefore(f.to()));
        int pageNum = Math.max(1, page);
        int pageSize = Math.clamp(size, 1, MAX_PAGE);
        Page<RequestLogEntity> result = logs.findAll(spec, PageRequest.of(pageNum - 1, pageSize, NEWEST_FIRST));
        return new LogPage(result.getContent().stream().map(RequestLogEntity::toLog).toList(),
                result.getTotalElements(), pageNum, pageSize);
    }

    @Transactional(readOnly = true)
    public List<ChannelModelStats> stats(int hours) {
        return logs.statsSince(Math.clamp(hours, 1, MAX_HOURS)).stream()
                .map(r -> new ChannelModelStats(r.getChannelId(), r.getModel(), r.getRequests(), r.getErrors(),
                        r.getAvgTtftMs(), r.getP95DurationMs(), r.getInputTokens(), r.getOutputTokens(),
                        r.getCacheReadTokens(), r.getCacheWriteTokens(), r.getCacheHitRate(), r.getCost()))
                .toList();
    }
}
