package com.lynn.gateway.admin;

import static com.lynn.gateway.repository.RequestLogFilters.channelId;
import static com.lynn.gateway.repository.RequestLogFilters.createdBefore;
import static com.lynn.gateway.repository.RequestLogFilters.model;
import static com.lynn.gateway.repository.RequestLogFilters.traceId;
import static com.lynn.gateway.repository.RequestLogFilters.userId;

import com.lynn.gateway.domain.ChannelModelStats;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.entity.RequestLogEntity;
import com.lynn.gateway.repository.RequestLogRepository;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 请求 trace 的查询；每次查询都限制条数或时间范围，保证开销可控。 */
@Service
public class TraceQueryService {
    static final int MAX_PAGE = 500;
    static final int MAX_HOURS = 24 * 90;

    private final RequestLogRepository logs;

    public TraceQueryService(RequestLogRepository logs) {
        this.logs = logs;
    }

    /** 按时间倒序；把上一页最后一行的 createdAt 作为 {@code before} 传入即可取下一页。 */
    @Transactional(readOnly = true)
    public List<RequestLog> find(UUID trace, Long user, Long channel, String modelName, OffsetDateTime before,
                                 int limit) {
        Specification<RequestLogEntity> spec = Specification.allOf(
                traceId(trace), userId(user), channelId(channel), model(modelName), createdBefore(before));
        return logs.findBy(spec, q -> q.sortBy(Sort.by(Sort.Direction.DESC, "createdAt"))
                        .limit(Math.clamp(limit, 1, MAX_PAGE)).all())
                .stream().map(RequestLogEntity::toLog).toList();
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
