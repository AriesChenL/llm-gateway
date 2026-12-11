package com.lynn.gateway.repository;

import com.lynn.gateway.entity.RequestLogEntity;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RequestLogRepository extends JpaRepository<RequestLogEntity, UUID>,
        JpaSpecificationExecutor<RequestLogEntity> {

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
