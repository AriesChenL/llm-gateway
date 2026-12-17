package com.lynn.gateway.repository;

import com.lynn.gateway.domain.ApiKeyOverview;
import com.lynn.gateway.domain.BreakdownRow;
import com.lynn.gateway.domain.PeriodTotals;
import com.lynn.gateway.domain.SessionPage;
import com.lynn.gateway.domain.SessionSummary;
import com.lynn.gateway.domain.StatsSummary;
import com.lynn.gateway.domain.SeriesPoint;
import com.lynn.gateway.domain.StatsGroup;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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

    private static final JsonMapper JSON = JsonMapper.builder().build();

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

    /** 全部 API Key，带所属用户、治理策略、最近使用时间（走 api_key_id + created_at 索引）、近 24 小时用量及当前预算周期已用费用。 */
    public List<ApiKeyOverview> keys(Long userId, String search) {
        String like = search == null || search.isBlank() ? null : "%" + search.trim().toLowerCase() + "%";
        List<?> rows = em.createNativeQuery("""
                        select k.id, k.name, k.key_prefix, k.enabled, k.rpm_limit, k.tpm_limit,
                               k.budget_usd, k.budget_period, k.budget_fallback_model,
                               cast(k.allowed_models as text), k.expires_at, k.created_at,
                               k.user_id, u.name,
                               (select max(l.created_at) from request_logs l where l.api_key_id = k.id),
                               coalesce(s.requests, 0), coalesce(s.cost, 0),
                               case
                                 when k.budget_usd is null then null
                                 when coalesce(k.budget_period, 'monthly') = 'total' then
                                   coalesce((select sum(l.cost) from request_logs l where l.api_key_id = k.id), 0)
                                 when k.budget_period = 'daily' then
                                   coalesce((select sum(l.cost) from request_logs l where l.api_key_id = k.id
                                     and l.created_at >= date_trunc('day', now() at time zone 'UTC') at time zone 'UTC'), 0)
                                 when k.budget_period = 'weekly' then
                                   coalesce((select sum(l.cost) from request_logs l where l.api_key_id = k.id
                                     and l.created_at >= date_trunc('week', now() at time zone 'UTC') at time zone 'UTC'), 0)
                                 else
                                   coalesce((select sum(l.cost) from request_logs l where l.api_key_id = k.id
                                     and l.created_at >= date_trunc('month', now() at time zone 'UTC') at time zone 'UTC'), 0)
                               end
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
        return rows.stream().map(r -> (Object[]) r).map(r -> new ApiKeyOverview(
                num(r[0]), (String) r[1], (String) r[2], (Boolean) r[3],
                intOrNull(r[4]), intOrNull(r[5]), (BigDecimal) r[6], (String) r[7], (String) r[8],
                parseStringList((String) r[9]), time(r[10]), time(r[11]),
                num(r[12]), (String) r[13], time(r[14]), num(r[15]), (BigDecimal) r[16], (BigDecimal) r[17]
        )).toList();
    }

    private static final String SESSION_SELECT = """
            select session_id,
                   count(*),
                   count(*) filter (where status_code is distinct from 200),
                   count(*) filter (where fallback_from_model is not null),
                   max(user_id),
                   max(api_key_id),
                   (array_agg(client_app order by created_at desc) filter (where client_app is not null))[1],
                   cast(jsonb_agg(distinct model order by model) as text),
                   (array_agg(cast(custom_headers as text) order by created_at desc) filter (where custom_headers is not null))[1],
                   min(created_at),
                   max(created_at),
                   coalesce(sum(duration_ms), 0),
                   coalesce(sum(input_tokens), 0),
                   coalesce(sum(output_tokens), 0),
                   coalesce(sum(cache_read_tokens), 0),
                   coalesce(sum(cache_write_tokens), 0),
                   coalesce(sum(cost), 0)
            from request_logs
            """;

    /** 按自定义 Session ID 分页聚合列表（按最近活跃时间倒序）。 */
    public SessionPage sessions(String search, Long userId, Long apiKeyId, String model,
                                String tagKey, String tagValue, OffsetDateTime from, OffsetDateTime to,
                                int page, int size) {
        StringBuilder where = new StringBuilder(" where session_id is not null");
        Map<String, Object> params = new LinkedHashMap<>();

        if (search != null && !search.isBlank()) {
            where.append(" and (lower(session_id) like :like or lower(coalesce(cast(custom_headers as text), '')) like :like)");
            params.put("like", "%" + search.trim().toLowerCase(Locale.ROOT) + "%");
        }
        if (userId != null) {
            where.append(" and user_id = :userId");
            params.put("userId", userId);
        }
        if (apiKeyId != null) {
            where.append(" and api_key_id = :apiKeyId");
            params.put("apiKeyId", apiKeyId);
        }
        if (model != null && !model.isBlank()) {
            where.append(" and model = :model");
            params.put("model", model.trim());
        }
        if (tagKey != null && !tagKey.isBlank()) {
            String key = tagKey.trim().toLowerCase(Locale.ROOT);
            params.put("tagKey", key);
            if (tagValue != null && !tagValue.isBlank()) {
                where.append(" and custom_headers ->> :tagKey = :tagValue");
                params.put("tagValue", tagValue.trim());
            } else {
                where.append(" and custom_headers ->> :tagKey is not null");
            }
        }
        if (from != null) {
            where.append(" and created_at >= :from");
            params.put("from", from);
        }
        if (to != null) {
            where.append(" and created_at < :to");
            params.put("to", to);
        }

        Query countQuery = em.createNativeQuery("select count(distinct session_id) from request_logs" + where);
        params.forEach(countQuery::setParameter);
        long total = num(countQuery.getSingleResult());
        if (total == 0) {
            return new SessionPage(List.of(), 0, page, size);
        }

        String dataSql = SESSION_SELECT + where
                + " group by session_id order by max(created_at) desc, session_id asc limit :limit offset :offset";
        Query dataQuery = em.createNativeQuery(dataSql);
        params.forEach(dataQuery::setParameter);
        dataQuery.setParameter("limit", size);
        dataQuery.setParameter("offset", (long) (page - 1) * size);
        List<?> rows = dataQuery.getResultList();
        List<SessionSummary> items = rows.stream().map(r -> toSessionSummary((Object[]) r)).toList();
        return new SessionPage(items, total, page, size);
    }

    /** 单个 Session 的全量聚合摘要（不存在返回 null）。 */
    public SessionSummary sessionSummary(String sessionId) {
        List<?> rows = em.createNativeQuery(SESSION_SELECT + " where session_id = :sid group by session_id")
                .setParameter("sid", sessionId)
                .getResultList();
        if (rows.isEmpty()) return null;
        return toSessionSummary((Object[]) rows.getFirst());
    }

    private static SessionSummary toSessionSummary(Object[] r) {
        long input = num(r[12]);
        long output = num(r[13]);
        long cacheRead = num(r[14]);
        long cacheWrite = num(r[15]);
        long allInput = input + cacheRead + cacheWrite;
        BigDecimal hitRate = allInput == 0 ? null
                : BigDecimal.valueOf(cacheRead).divide(BigDecimal.valueOf(allInput), 4, RoundingMode.HALF_UP);
        return new SessionSummary(
                (String) r[0],
                num(r[1]),
                num(r[2]),
                num(r[3]),
                num(r[4]),
                num(r[5]),
                (String) r[6],
                parseStringList((String) r[7]),
                parseStringMap((String) r[8]),
                time(r[9]),
                time(r[10]),
                num(r[11]),
                input,
                output,
                cacheRead,
                cacheWrite,
                hitRate,
                (BigDecimal) r[16]);
    }

    private static Map<String, String> parseStringMap(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return Map.of();
        try {
            JsonNode obj = JSON.readTree(rawJson);
            if (!obj.isObject() || obj.isEmpty()) return Map.of();
            Map<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> e : obj.properties()) {
                String v = e.getValue().asString("");
                if (!v.isEmpty()) out.put(e.getKey(), v);
            }
            return out.isEmpty() ? Map.of() : Map.copyOf(out);
        } catch (JacksonException ignored) {
            return Map.of();
        }
    }

    private static Integer intOrNull(Object o) {
        return o == null ? null : ((Number) o).intValue();
    }

    private static List<String> parseStringList(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return List.of();
        try {
            JsonNode arr = JSON.readTree(rawJson);
            if (!arr.isArray() || arr.isEmpty()) return List.of();
            List<String> out = new ArrayList<>(arr.size());
            for (JsonNode n : arr) {
                String s = n.asString("");
                if (!s.isEmpty()) out.add(s);
            }
            return List.copyOf(out);
        } catch (JacksonException ignored) {
            return List.of();
        }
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
