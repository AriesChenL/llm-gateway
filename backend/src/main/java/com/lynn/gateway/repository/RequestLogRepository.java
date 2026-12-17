package com.lynn.gateway.repository;

import com.lynn.gateway.entity.RequestLogEntity;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RequestLogRepository extends JpaRepository<RequestLogEntity, UUID>,
        JpaSpecificationExecutor<RequestLogEntity> {

    /** 统计单个 API Key 累计总花费（用于 total 预算校验）。 */
    @Query("select coalesce(sum(l.cost), 0) from RequestLogEntity l where l.apiKeyId = :apiKeyId")
    BigDecimal sumCostByApiKey(@Param("apiKeyId") long apiKeyId);

    /** 统计单个 API Key 自指定时间起的周期花费（走 request_logs_key_idx 索引）。 */
    @Query("select coalesce(sum(l.cost), 0) from RequestLogEntity l where l.apiKeyId = :apiKeyId and l.createdAt >= :since")
    BigDecimal sumCostByApiKeySince(@Param("apiKeyId") long apiKeyId, @Param("since") OffsetDateTime since);

    long countByRequestPreviewIsNotNull();

    @Query("select min(l.createdAt) from RequestLogEntity l")
    OffsetDateTime findOldestCreatedAt();

    /** 一级清理：分批清空过期记录的 request_preview 与 response_preview 大文本，保留哈希、Session、Token 与费用统计。 */
    @Modifying
    @Query(value = """
            update request_logs set request_preview = null, response_preview = null
            where trace_id in (
                select trace_id from request_logs
                where (request_preview is not null or response_preview is not null) and created_at < :cutoff
                limit :limit
            )""", nativeQuery = true)
    int clearExpiredPreviewsBatch(@Param("cutoff") OffsetDateTime cutoff, @Param("limit") int limit);

    /** 按时间正序拉取指定 Session 内的全部请求记录（带条数上限保护），供 ReAct Agent 会话逐步回溯。 */
    List<RequestLogEntity> findBySessionIdOrderByCreatedAtAscTraceIdAsc(String sessionId,
                                                                       org.springframework.data.domain.Pageable pageable);

    /** 二级清理：分批删除超过保留期的历史 Trace 行，避免单次大事务锁表。 */
    @Modifying
    @Query(value = """
            delete from request_logs
            where trace_id in (
                select trace_id from request_logs
                where created_at < :cutoff
                limit :limit
            )""", nativeQuery = true)
    int deleteExpiredLogsBatch(@Param("cutoff") OffsetDateTime cutoff, @Param("limit") int limit);

    /** {@link #statsSince} 的一行结果；getter 名与 SQL 别名一一对应。 */
    interface StatsRow {
        Long getChannelId();
        String getModel();
        long getRequests();
        long getErrors();
        Long getAvgTtftMs();
        double getP95DurationMs();
        long getInputTokens();
        long getOutputTokens();
        long getCacheReadTokens();
        long getCacheWriteTokens();
        BigDecimal getCacheHitRate();
        BigDecimal getCost();
    }

    /** 用原生 SQL：percentile_cont 和 filter 聚合 JPQL 不支持。 */
    @Query(value = """
            select channel_id as "channelId", model as "model", count(*) as "requests",
                   count(*) filter (where status_code is distinct from 200) as "errors",
                   round(avg(ttft_ms))::bigint as "avgTtftMs",
                   percentile_cont(0.95) within group (order by duration_ms) as "p95DurationMs",
                   sum(input_tokens)::bigint as "inputTokens", sum(output_tokens)::bigint as "outputTokens",
                   sum(cache_read_tokens)::bigint as "cacheReadTokens", sum(cache_write_tokens)::bigint as "cacheWriteTokens",
                   round(sum(cache_read_tokens)::numeric
                         / nullif(sum(input_tokens + cache_read_tokens + cache_write_tokens), 0), 4) as "cacheHitRate",
                   sum(cost) as "cost"
            from request_logs where created_at > now() - make_interval(hours => :hours)
            group by channel_id, model order by count(*) desc""", nativeQuery = true)
    List<StatsRow> statsSince(@Param("hours") int hours);
}
