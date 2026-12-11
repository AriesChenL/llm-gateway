package com.lynn.gateway;

import java.math.BigDecimal;
import java.net.URI;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Admin API behind {@link AdminAuth}. Upstream keys are write-only: never returned. */
@RestController
@RequestMapping("/admin")
public class AdminController {
    private static final SecureRandom RANDOM = new SecureRandom();

    public record ChannelInput(String name, String protocol, String baseUrl, String apiKey, List<String> models,
                               Map<String, String> modelMap, Integer priority, Integer weight, Boolean enabled) {}

    public record ModelPrice(String name, BigDecimal inputPrice, BigDecimal outputPrice,
                             BigDecimal cacheReadPrice, BigDecimal cacheWritePrice) {}

    public record UserInput(String name, BigDecimal groupRatio) {}

    public record TopUp(BigDecimal amount) {}

    public record KeyInput(String name) {}

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final SecretBox secrets;

    public AdminController(JdbcClient jdbc, JsonMapper json, SecretBox secrets) {
        this.jdbc = jdbc;
        this.json = json;
        this.secrets = secrets;
    }

    // ---- channels

    @GetMapping("/channels")
    public List<Map<String, Object>> channels() {
        return jdbc.sql("""
                        select id, name, protocol, base_url, array_to_json(models)::text models, model_map::text model_map,
                               priority, weight, enabled from channels order by priority desc, id""")
                .query().listOfRows().stream().map(this::parseJsonColumns).toList();
    }

    @PostMapping("/channels")
    public Map<String, Object> createChannel(@RequestBody ChannelInput in) {
        validate(in, true);
        long id = jdbc.sql("""
                        insert into channels (name, protocol, base_url, api_key, models, model_map, priority, weight, enabled)
                        values (:name, :protocol, :baseUrl, :apiKey, :models, cast(:modelMap as jsonb), :priority, :weight, :enabled)
                        returning id""")
                .params(channelParams(in))
                .param("apiKey", secrets.encrypt(in.apiKey()))
                .query(Long.class).single();
        return Map.of("id", id);
    }

    @PutMapping("/channels/{id}")
    public void updateChannel(@PathVariable long id, @RequestBody ChannelInput in) {
        validate(in, false);
        boolean newKey = in.apiKey() != null && !in.apiKey().isBlank();
        int n = jdbc.sql("""
                        update channels set name = :name, protocol = :protocol, base_url = :baseUrl, models = :models,
                               model_map = cast(:modelMap as jsonb), priority = :priority, weight = :weight, enabled = :enabled,
                               api_key = coalesce(:apiKey, api_key)
                        where id = :id""")
                .params(channelParams(in))
                .param("apiKey", newKey ? secrets.encrypt(in.apiKey()) : null)
                .param("id", id)
                .update();
        if (n == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    @DeleteMapping("/channels/{id}")
    public void deleteChannel(@PathVariable long id) {
        jdbc.sql("delete from channels where id = :id").param("id", id).update();
    }

    private Map<String, Object> channelParams(ChannelInput in) {
        return Map.of(
                "name", in.name(),
                "protocol", in.protocol(),
                "baseUrl", in.baseUrl().endsWith("/") ? in.baseUrl().substring(0, in.baseUrl().length() - 1) : in.baseUrl(),
                "models", in.models().toArray(String[]::new),
                "modelMap", json.writeValueAsString(in.modelMap() == null ? Map.of() : in.modelMap()),
                "priority", in.priority() == null ? 0 : in.priority(),
                "weight", in.weight() == null ? 1 : in.weight(),
                "enabled", in.enabled() == null || in.enabled());
    }

    private static void validate(ChannelInput in, boolean creating) {
        require(in.name() != null && !in.name().isBlank(), "name is required");
        require("openai".equals(in.protocol()) || "anthropic".equals(in.protocol()), "protocol must be openai or anthropic");
        require(in.baseUrl() != null && in.baseUrl().matches("https?://.+"), "baseUrl must be an http(s) URL");
        require(URI.create(in.baseUrl()).getHost() != null, "baseUrl has no host");
        require(!creating || (in.apiKey() != null && !in.apiKey().isBlank()), "apiKey is required");
        require(in.models() != null && !in.models().isEmpty() && in.models().stream().noneMatch(m -> m == null || m.isBlank()),
                "models must be a non-empty list of names");
        require(in.weight() == null || in.weight() > 0, "weight must be > 0");
    }

    // ---- model prices (USD per 1M tokens)

    @GetMapping("/models")
    public List<Map<String, Object>> models() {
        return jdbc.sql("select * from models order by name").query().listOfRows();
    }

    @PutMapping("/models")
    public void upsertModel(@RequestBody ModelPrice m) {
        require(m.name() != null && !m.name().isBlank(), "name is required");
        for (BigDecimal price : new BigDecimal[] {m.inputPrice(), m.outputPrice(), m.cacheReadPrice(), m.cacheWritePrice()}) {
            require(price != null && price.signum() >= 0, "all four prices are required and must be >= 0");
        }
        jdbc.sql("""
                        insert into models (name, input_price, output_price, cache_read_price, cache_write_price)
                        values (:name, :in, :out, :cr, :cw)
                        on conflict (name) do update set input_price = excluded.input_price, output_price = excluded.output_price,
                            cache_read_price = excluded.cache_read_price, cache_write_price = excluded.cache_write_price""")
                .param("name", m.name()).param("in", m.inputPrice()).param("out", m.outputPrice())
                .param("cr", m.cacheReadPrice()).param("cw", m.cacheWritePrice())
                .update();
    }

    @DeleteMapping("/models")
    public void deleteModel(@RequestParam String name) {
        jdbc.sql("delete from models where name = :n").param("n", name).update();
    }

    // ---- users, balance, keys

    @GetMapping("/users")
    public List<Map<String, Object>> users() {
        return jdbc.sql("select id, name, balance, group_ratio, created_at from users order by id").query().listOfRows();
    }

    @PostMapping("/users")
    public Map<String, Object> createUser(@RequestBody UserInput in) {
        validate(in);
        long id = jdbc.sql("insert into users (name, group_ratio) values (:n, :r) returning id")
                .param("n", in.name()).param("r", in.groupRatio() == null ? BigDecimal.ONE : in.groupRatio())
                .query(Long.class).single();
        return Map.of("id", id);
    }

    @PutMapping("/users/{id}")
    public void updateUser(@PathVariable long id, @RequestBody UserInput in) {
        validate(in);
        int n = jdbc.sql("update users set name = :n, group_ratio = coalesce(:r, group_ratio) where id = :id")
                .param("n", in.name()).param("r", in.groupRatio()).param("id", id).update();
        if (n == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    private static void validate(UserInput in) {
        require(in.name() != null && !in.name().isBlank(), "name is required");
        require(in.groupRatio() == null || in.groupRatio().signum() >= 0, "groupRatio must be >= 0");
    }

    /** Adds amount (USD) to the balance; a negative amount corrects a mistaken top-up. */
    @PostMapping("/users/{id}/topup")
    public Map<String, Object> topUp(@PathVariable long id, @RequestBody TopUp in) {
        require(in.amount() != null && in.amount().signum() != 0, "amount must be non-zero");
        return jdbc.sql("update users set balance = balance + :a where id = :id returning balance")
                .param("a", in.amount()).param("id", id)
                .query(BigDecimal.class).optional()
                .map(b -> Map.<String, Object>of("balance", b))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/users/{id}/keys")
    public List<Map<String, Object>> keys(@PathVariable long id) {
        return jdbc.sql("select id, name, key_prefix, enabled, created_at from api_keys where user_id = :u order by id")
                .param("u", id).query().listOfRows();
    }

    /** Returns the plain key once; only its hash is stored. */
    @PostMapping("/users/{id}/keys")
    public Map<String, Object> createKey(@PathVariable long id, @RequestBody KeyInput in) {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String key = "sk-" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        long keyId = jdbc.sql("""
                        insert into api_keys (user_id, key_hash, key_prefix, name)
                        select id, :h, :p, :n from users where id = :u returning id""")
                .param("u", id).param("h", Store.sha256Hex(key)).param("p", key.substring(0, 8)).param("n", in.name())
                .query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return Map.of("id", keyId, "key", key);
    }

    @DeleteMapping("/keys/{id}")
    public void disableKey(@PathVariable long id) {
        jdbc.sql("update api_keys set enabled = false where id = :id").param("id", id).update();
    }

    // ---- traces

    @GetMapping("/logs")
    public List<Map<String, Object>> logs(@RequestParam(required = false) Long userId,
                                          @RequestParam(required = false) Long channelId,
                                          @RequestParam(required = false) String model,
                                          @RequestParam(required = false) OffsetDateTime before,
                                          @RequestParam(defaultValue = "50") int limit) {
        return jdbc.sql("""
                        select trace_id, created_at, user_id, api_key_id, protocol, model, stream, channel_id, upstream_model,
                               status_code, error, attempts::text attempts, ttft_ms, duration_ms, input_tokens, output_tokens,
                               cache_read_tokens, cache_write_tokens, cost
                        from request_logs
                        where (cast(:userId as bigint) is null or user_id = :userId)
                          and (cast(:channelId as bigint) is null or channel_id = :channelId)
                          and (cast(:model as text) is null or model = :model)
                          and (cast(:before as timestamptz) is null or created_at < :before)
                        order by created_at desc limit :limit""")
                .param("userId", userId).param("channelId", channelId).param("model", model)
                .param("before", before).param("limit", Math.clamp(limit, 1, 500))
                .query().listOfRows().stream().map(this::parseJsonColumns).toList();
    }

    @GetMapping("/stats")
    public List<Map<String, Object>> stats(@RequestParam(defaultValue = "24") int hours) {
        return jdbc.sql("""
                        select channel_id, model, count(*) requests,
                               count(*) filter (where status_code is distinct from 200) errors,
                               round(avg(ttft_ms)) avg_ttft_ms,
                               percentile_cont(0.95) within group (order by duration_ms) p95_duration_ms,
                               sum(input_tokens) input_tokens, sum(output_tokens) output_tokens,
                               sum(cache_read_tokens) cache_read_tokens, sum(cache_write_tokens) cache_write_tokens,
                               round(sum(cache_read_tokens)::numeric
                                     / nullif(sum(input_tokens + cache_read_tokens + cache_write_tokens), 0), 4) cache_hit_rate,
                               sum(cost) cost
                        from request_logs where created_at > now() - make_interval(hours => :h)
                        group by channel_id, model order by requests desc""")
                .param("h", Math.clamp(hours, 1, 24 * 90))
                .query().listOfRows();
    }

    private Map<String, Object> parseJsonColumns(Map<String, Object> row) {
        var copy = new LinkedHashMap<>(row);
        for (String col : List.of("models", "model_map", "attempts")) {
            if (copy.get(col) instanceof String s) copy.put(col, json.readTree(s));
        }
        return copy;
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> onError(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode())
                .body(Map.of("error", e.getReason() == null ? e.getStatusCode().toString() : e.getReason()));
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
