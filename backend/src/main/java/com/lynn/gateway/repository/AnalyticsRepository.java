package com.lynn.gateway.repository;

import com.lynn.gateway.domain.ApiKeyOverview;
import com.lynn.gateway.domain.BreakdownRow;
import com.lynn.gateway.domain.PeriodTotals;
import com.lynn.gateway.domain.StatsSummary;
import com.lynn.gateway.domain.SeriesPoint;
import com.lynn.gateway.domain.StatsGroup;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.stereotype.Repository;

/**
 * 看板和 Key 页用的聚合查询。用原生 SQL：要用 date_trunc、percentile_cont、filter 聚合和动态分组，
 * JPQL 都做不了。分组列来自 {@link StatsGroup} 白名单，时区和桶大小由调用方校验过。
 */
@Repository
public class AnalyticsRepository {
    private static final String METRICS = """
            count(*),
            count(*) filter (where status_code is distinct from 200),
            coalesce(sum(input_tokens), 0), coalesce(sum(output_tokens), 0),
            coalesce(sum(cache_read_tokens), 0), coalesce(sum(cache_write_tokens), 0),
            coalesce(sum(cost), 0),
            percentile_cont(0.5) within group (order by duration_ms),
            percentile_cont(0.95) within group (order by duration_ms),
            avg(ttft_ms)""";

    @PersistenceContext
    private EntityManager em;

    /** @param bucket hour 或 day；@param zone 合法的时区 ID */
    public List<SeriesPoint> series(int hours, String bucket, String zone, StatsGroup group) {
        String sql = "select to_char(date_trunc(:bucket, created_at at time zone :zone), 'YYYY-MM-DD\"T\"HH24:MI'), "
                + group.column + ", " + METRICS
                + " from request_logs where created_at > now() - make_interval(hours => :hours)"
                + " group by 1, 2 order by 1, 2";
        List<?> rows = em.createNativeQuery(sql)
                .setParameter("bucket", bucket).setParameter("zone", zone).setParameter("hours", hours)
                .getResultList();
        return rows.stream().map(r -> (Object[]) r).map(r -> new SeriesPoint((String) r[0], (String) r[1],
                num(r[2]), num(r[3]), num(r[4]), num(r[5]), num(r[6]), num(r[7]), (BigDecimal) r[8],
                dbl(r[9]), dbl(r[10]), dbl(r[11]))).toList();
    }

    /** 按维度汇总，花费高的在前。 */
    public List<BreakdownRow> breakdown(int hours, StatsGroup group, int limit) {
        String sql = "select " + group.column + ", " + METRICS
                + " from request_logs where created_at > now() - make_interval(hours => :hours)"
                + " group by 1 order by 8 desc, 2 desc limit :limit";
        List<?> rows = em.createNativeQuery(sql).setParameter("hours", hours).setParameter("limit", limit)
                .getResultList();
        return rows.stream().map(r -> (Object[]) r).map(r -> {
            long input = num(r[3]), cacheRead = num(r[5]), cacheWrite = num(r[6]);
            long allInput = input + cacheRead + cacheWrite;
            BigDecimal hitRate = allInput == 0 ? null
                    : BigDecimal.valueOf(cacheRead).divide(BigDecimal.valueOf(allInput), 4, RoundingMode.HALF_UP);
            return new BreakdownRow((String) r[0], num(r[1]), num(r[2]), input, num(r[4]), cacheRead, cacheWrite,
                    (BigDecimal) r[7], hitRate, dbl(r[9]), dbl(r[10]));
        }).toList();
    }

    /** 一次扫描同时算出最近 {@code hours} 小时和它之前同样长的一段时间的汇总。 */
    public StatsSummary summary(int hours) {
        String window = "created_at > now() - make_interval(hours => :hours)";
        String prev = "created_at <= now() - make_interval(hours => :hours) and created_at > now() - make_interval(hours => :hours * 2)";
        StringBuilder sql = new StringBuilder("select ");
        for (String w : new String[] {window, prev}) {
            sql.append("count(*) filter (where ").append(w).append("), ")
               .append("count(*) filter (where ").append(w).append(" and status_code is distinct from 200), ");
            for (String col : new String[] {"input_tokens", "output_tokens", "cache_read_tokens", "cache_write_tokens", "cost"}) {
                sql.append("coalesce(sum(").append(col).append(") filter (where ").append(w).append("), 0), ");
            }
        }
        sql.setLength(sql.length() - 2);
        sql.append(" from request_logs where created_at > now() - make_interval(hours => :hours * 2)");
        Object[] r = (Object[]) em.createNativeQuery(sql.toString()).setParameter("hours", hours).getSingleResult();
        return new StatsSummary(totals(r, 0), totals(r, 7));
    }

    private static PeriodTotals totals(Object[] r, int i) {
        return new PeriodTotals(num(r[i]), num(r[i + 1]), num(r[i + 2]), num(r[i + 3]), num(r[i + 4]), num(r[i + 5]),
                (BigDecimal) r[i + 6]);
    }

    /** 全部 API Key，带所属用户、最近使用时间（走 api_key_id + created_at 索引）和近 24 小时用量。 */
    public List<ApiKeyOverview> keys(Long userId, String search) {
        String like = search == null || search.isBlank() ? null : "%" + search.trim().toLowerCase() + "%";
        List<?> rows = em.createNativeQuery("""
                        select k.id, k.name, k.key_prefix, k.enabled, k.rpm_limit, k.created_at, k.user_id, u.name,
                               (select max(l.created_at) from request_logs l where l.api_key_id = k.id),
                               coalesce(s.requests, 0), coalesce(s.cost, 0)
                        from api_keys k
                        join users u on u.id = k.user_id
                        left join (select api_key_id, count(*) requests, sum(cost) cost from request_logs
                                   where created_at > now() - interval '24 hours' group by api_key_id) s
                               on s.api_key_id = k.id
                        where (cast(:userId as bigint) is null or k.user_id = :userId)
                          and (cast(:like as text) is null or lower(coalesce(k.name, '')) like :like
                               or lower(k.key_prefix) like :like or lower(u.name) like :like)
                        order by k.id desc""")
                .setParameter("userId", userId).setParameter("like", like)
                .getResultList();
        return rows.stream().map(r -> (Object[]) r).map(r -> new ApiKeyOverview(num(r[0]), (String) r[1],
                (String) r[2], (Boolean) r[3], r[4] == null ? null : ((Number) r[4]).intValue(), time(r[5]),
                num(r[6]), (String) r[7], time(r[8]), num(r[9]), (BigDecimal) r[10])).toList();
    }

    private static long num(Object o) {
        return o == null ? 0 : ((Number) o).longValue();
    }

    private static Double dbl(Object o) {
        return o == null ? null : ((Number) o).doubleValue();
    }

    /** Postgres 驱动对 timestamptz 可能返回 Timestamp、Instant 或 OffsetDateTime，统一成 OffsetDateTime。 */
    private static OffsetDateTime time(Object o) {
        return switch (o) {
            case null -> null;
            case OffsetDateTime t -> t;
            case Timestamp t -> t.toInstant().atOffset(ZoneOffset.UTC);
            case java.time.Instant t -> t.atOffset(ZoneOffset.UTC);
            default -> throw new IllegalStateException("unexpected time type " + o.getClass());
        };
    }
}
