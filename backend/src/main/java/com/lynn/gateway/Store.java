package com.lynn.gateway;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class Store {
    public record ApiKey(long id, long userId) {}

    public record Channel(long id, String name, String baseUrl, String apiKey,
                          Map<String, String> modelMap, int priority, int weight) {}

    /** User balance plus the model's prices; prices are null when the model has no row in models. */
    public record Billing(BigDecimal balance, BigDecimal groupRatio, BigDecimal inputPrice, BigDecimal outputPrice,
                          BigDecimal cacheReadPrice, BigDecimal cacheWritePrice) {
        public boolean priced() {
            return inputPrice != null;
        }

        public BigDecimal cost(Trace.Usage u) {
            if (!priced()) return BigDecimal.ZERO;
            BigDecimal perMillion = inputPrice.multiply(BigDecimal.valueOf(u.input))
                    .add(outputPrice.multiply(BigDecimal.valueOf(u.output)))
                    .add(cacheReadPrice.multiply(BigDecimal.valueOf(u.cacheRead)))
                    .add(cacheWritePrice.multiply(BigDecimal.valueOf(u.cacheWrite)));
            return perMillion.multiply(groupRatio).divide(BigDecimal.valueOf(1_000_000), 10, RoundingMode.HALF_UP);
        }
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final SecretBox secrets;

    public Store(JdbcClient jdbc, JsonMapper json, SecretBox secrets) {
        this.jdbc = jdbc;
        this.json = json;
        this.secrets = secrets;
    }

    public static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Optional<ApiKey> findKey(String plainKey) {
        if (plainKey == null || plainKey.isBlank()) return Optional.empty();
        return jdbc.sql("select id, user_id from api_keys where key_hash = :h and enabled")
                .param("h", sha256Hex(plainKey))
                .query((rs, i) -> new ApiKey(rs.getLong("id"), rs.getLong("user_id")))
                .optional();
    }

    public Billing billing(long userId, String model) {
        return jdbc.sql("""
                        select u.balance, u.group_ratio, m.input_price, m.output_price, m.cache_read_price, m.cache_write_price
                        from users u left join models m on m.name = :m where u.id = :u""")
                .param("u", userId).param("m", model)
                .query((rs, i) -> new Billing(rs.getBigDecimal(1), rs.getBigDecimal(2), rs.getBigDecimal(3),
                        rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getBigDecimal(6)))
                .single();
    }

    public List<Channel> channels(Protocol protocol, String model) {
        return jdbc.sql("""
                        select id, name, base_url, api_key, model_map, priority, weight from channels
                        where enabled and protocol = :p and :m = any(models)""")
                .param("p", protocol.dbName())
                .param("m", model)
                .query((rs, i) -> new Channel(rs.getLong("id"), rs.getString("name"), rs.getString("base_url"),
                        secrets.decrypt(rs.getString("api_key")),
                        json.readValue(rs.getString("model_map"), new TypeReference<Map<String, String>>() {}),
                        rs.getInt("priority"), rs.getInt("weight")))
                .list();
    }

    public List<String> models() {
        return jdbc.sql("select distinct unnest(models) m from channels where enabled order by m")
                .query(String.class).list();
    }

    /** Charges the user and writes the trace together, so balance and logs never disagree. */
    @Transactional
    public void finish(Trace t) {
        if (t.cost.signum() > 0) {
            jdbc.sql("update users set balance = balance - :c where id = :u").param("c", t.cost).param("u", t.userId).update();
        }
        jdbc.sql("""
                        insert into request_logs (trace_id, user_id, api_key_id, protocol, model, stream, channel_id,
                            upstream_model, status_code, error, attempts, ttft_ms, duration_ms,
                            input_tokens, output_tokens, cache_read_tokens, cache_write_tokens, cost)
                        values (:traceId, :userId, :apiKeyId, :protocol, :model, :stream, :channelId,
                            :upstreamModel, :statusCode, :error, cast(:attempts as jsonb), :ttftMs, :durationMs,
                            :input, :output, :cacheRead, :cacheWrite, :cost)""")
                .param("traceId", t.traceId)
                .param("userId", t.userId)
                .param("apiKeyId", t.apiKeyId)
                .param("protocol", t.protocol.dbName())
                .param("model", t.model)
                .param("stream", t.stream)
                .param("channelId", t.channelId)
                .param("upstreamModel", t.upstreamModel)
                .param("statusCode", t.statusCode)
                .param("error", t.error)
                .param("attempts", json.writeValueAsString(t.attempts))
                .param("ttftMs", t.ttftMs)
                .param("durationMs", t.durationMs)
                .param("input", t.usage.input)
                .param("output", t.usage.output)
                .param("cacheRead", t.usage.cacheRead)
                .param("cacheWrite", t.usage.cacheWrite)
                .param("cost", t.cost)
                .update();
    }
}
