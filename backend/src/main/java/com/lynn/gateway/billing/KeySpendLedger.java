package com.lynn.gateway.billing;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** API Key 按 UTC 自然日累计的花费账本；与扣费同一事务写入，不受请求日志清理影响。 */
@Component
public class KeySpendLedger {
    public record KeyDay(long apiKeyId, LocalDate day) {}

    private final JdbcTemplate jdbc;

    public KeySpendLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 调用方按固定顺序传入，避免多实例并发更新时互相死锁。 */
    public void add(List<Map.Entry<KeyDay, BigDecimal>> costs) {
        jdbc.batchUpdate("""
                insert into api_key_daily_costs (api_key_id, day, cost) values (?, ?, ?)
                on conflict (api_key_id, day) do update set cost = api_key_daily_costs.cost + excluded.cost""",
                costs, costs.size(), (ps, e) -> {
                    ps.setLong(1, e.getKey().apiKeyId());
                    ps.setDate(2, Date.valueOf(e.getKey().day()));
                    ps.setBigDecimal(3, e.getValue());
                });
    }

    /** {@code from} 为 null 表示累计全部历史。 */
    public BigDecimal spentSince(long apiKeyId, LocalDate from) {
        return jdbc.queryForObject("""
                select coalesce(sum(cost), 0) from api_key_daily_costs
                where api_key_id = ? and day >= coalesce(cast(? as date), date '-infinity')""",
                BigDecimal.class, apiKeyId, from == null ? null : Date.valueOf(from));
    }
}
