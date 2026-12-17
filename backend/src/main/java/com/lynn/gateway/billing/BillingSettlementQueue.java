package com.lynn.gateway.billing;

import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.repository.UserRepository;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 异步批量计费与 Trace 刷盘队列：
 * <ul>
 *   <li>响应写回客户端后立即入队，热路径零数据库行锁阻塞；</li>
 *   <li>后台按批次（默认 256 条 / 100ms）将同用户的多笔扣费聚合为单条 {@code UPDATE users}（按 userId 升序防死锁），
 *       配合 PostgreSQL {@code reWriteBatchedInserts=true} 单次往返批量插入 {@code request_logs}；</li>
 *   <li>支持同步模式（{@code gateway.billing.async-settle=false}）与有界队列满载回退同步落库；</li>
 *   <li>{@link #shutdown()} 优雅停机时自动清空全部在途任务，保证零丢账、零丢日志。</li>
 * </ul>
 */
@Component
public class BillingSettlementQueue {
    private static final Logger log = LoggerFactory.getLogger(BillingSettlementQueue.class);

    private static final String INSERT_LOG_SQL = """
            insert into request_logs (
                trace_id, user_id, api_key_id, protocol, model, requested_model, stream,
                channel_id, upstream_model, status_code, error, attempts, ttft_ms, duration_ms,
                input_tokens, output_tokens, cache_read_tokens, cache_write_tokens, cost,
                system_hash, prefix_hash, message_count, request_preview,
                fallback_from_model, fallback_reason, client_app,
                session_id, custom_headers, response_preview
            ) values (
                ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, cast(? as jsonb), ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?,
                ?, cast(? as jsonb), ?
            )""";

    public record SettlementTask(
            long userId,
            BigDecimal cost,
            ApiKey apiKey,
            Instant startedAt,
            Supplier<RequestLog> logSupplier,
            Runnable postFlushAlertHook,
            CountDownLatch flushBarrier
    ) {
        public SettlementTask(long userId, BigDecimal cost, ApiKey apiKey, Instant startedAt,
                              Supplier<RequestLog> logSupplier, Runnable postFlushAlertHook) {
            this(userId, cost, apiKey, startedAt, logSupplier, postFlushAlertHook, null);
        }

        static SettlementTask barrier(CountDownLatch latch) {
            return new SettlementTask(0L, BigDecimal.ZERO, null, null, null, null, latch);
        }

        boolean isBarrier() {
            return flushBarrier != null;
        }
    }

    private final BillingProperties props;
    private final UserRepository users;
    private final AccountCache accountCache;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final LinkedBlockingQueue<SettlementTask> queue;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Thread worker;

    public BillingSettlementQueue(BillingProperties props, UserRepository users, AccountCache accountCache,
                                  JdbcTemplate jdbc, TransactionTemplate tx, JsonMapper json) {
        this.props = props == null ? BillingProperties.defaults() : props;
        this.users = users;
        this.accountCache = accountCache;
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
        this.queue = new LinkedBlockingQueue<>(this.props.queueCapacity());
        if (this.props.asyncSettle()) {
            this.worker = Thread.ofPlatform().daemon(true).name("billing-settlement-flusher").start(this::runLoop);
            log.info("async batched billing settlement enabled (batchSize={}, flushInterval={}ms, queueCapacity={})",
                    this.props.batchSize(), this.props.flushInterval().toMillis(), this.props.queueCapacity());
        } else {
            this.worker = null;
        }
    }

    /** 提交一条结算任务：先本地扣减缓存余额，再入异步批处理队列（关闭异步或队列满载时直接同步落库）。 */
    public void submit(SettlementTask task) {
        if (task == null) return;
        accountCache.deductLocal(task.userId(), task.cost());
        if (!props.asyncSettle() || !running.get()) {
            flushBatch(List.of(task));
            return;
        }
        if (!queue.offer(task)) {
            log.warn("billing settlement queue full (capacity={}), falling back to synchronous flush", props.queueCapacity());
            flushBatch(List.of(task));
        }
    }

    /** 立即刷空当前队列中的所有待结算记录并等待落库提交完成（供测试或停机前调用）。 */
    public void flushNow() {
        if (worker != null && worker.isAlive() && running.get()) {
            CountDownLatch latch = new CountDownLatch(1);
            if (queue.offer(SettlementTask.barrier(latch))) {
                try {
                    if (!latch.await(15, TimeUnit.SECONDS)) {
                        log.warn("timed out waiting for billing settlement flush barrier");
                    }
                    return;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        drainAllDirectly();
    }

    private void drainAllDirectly() {
        List<SettlementTask> batch = new ArrayList<>(props.batchSize());
        while (queue.drainTo(batch, props.batchSize()) > 0) {
            flushBatchAndReleaseBarriers(batch);
            batch.clear();
        }
    }

    @PreDestroy
    void shutdown() {
        running.set(false);
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        drainAllDirectly();
    }

    private void runLoop() {
        int maxBatch = props.batchSize();
        long waitWindowNs = props.flushInterval().toNanos();
        List<SettlementTask> batch = new ArrayList<>(maxBatch);

        while (running.get() || !queue.isEmpty()) {
            try {
                SettlementTask first = queue.poll(200, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                batch.add(first);
                boolean hasBarrier = first.isBarrier();
                long deadline = System.nanoTime() + waitWindowNs;
                while (!hasBarrier && batch.size() < maxBatch) {
                    int drained = queue.drainTo(batch, maxBatch - batch.size());
                    if (drained > 0) {
                        for (int i = batch.size() - drained; i < batch.size(); i++) {
                            if (batch.get(i).isBarrier()) {
                                hasBarrier = true;
                                break;
                            }
                        }
                    }
                    if (hasBarrier || batch.size() >= maxBatch || !running.get()) break;
                    long remainNs = deadline - System.nanoTime();
                    if (remainNs <= 0) break;
                    SettlementTask next = queue.poll(Math.min(remainNs, 10_000_000L), TimeUnit.NANOSECONDS);
                    if (next != null) {
                        batch.add(next);
                        if (next.isBarrier()) hasBarrier = true;
                    }
                }
                flushBatchAndReleaseBarriers(batch);
            } catch (InterruptedException e) {
                if (!batch.isEmpty()) {
                    try {
                        flushBatchAndReleaseBarriers(batch);
                    } catch (RuntimeException ex) {
                        log.error("billing settlement shutdown flush failed for {} items", batch.size(), ex);
                        releaseBarriers(batch);
                    }
                }
                if (!running.get()) break;
            } catch (RuntimeException e) {
                log.error("billing settlement batch failed for {} items", batch.size(), e);
                releaseBarriers(batch);
            } finally {
                batch.clear();
            }
        }
        drainAllDirectly();
    }

    private void flushBatchAndReleaseBarriers(List<SettlementTask> raw) {
        List<SettlementTask> real = new ArrayList<>(raw.size());
        for (SettlementTask t : raw) {
            if (!t.isBarrier()) real.add(t);
        }
        try {
            if (!real.isEmpty()) {
                flushBatch(real);
            }
        } finally {
            releaseBarriers(raw);
        }
    }

    private static void releaseBarriers(List<SettlementTask> items) {
        for (SettlementTask t : items) {
            if (t.isBarrier()) t.flushBarrier().countDown();
        }
    }

    private void flushBatch(List<SettlementTask> tasks) {
        if (tasks.isEmpty()) return;
        List<RequestLog> resolvedLogs = new ArrayList<>(tasks.size());
        Map<Long, BigDecimal> costByUser = new TreeMap<>();
        Map<String, Runnable> dedupAlertHooks = new LinkedHashMap<>();

        for (SettlementTask task : tasks) {
            RequestLog entry = task.logSupplier().get();
            resolvedLogs.add(entry);
            BigDecimal cost = entry.cost();
            if (cost != null && cost.signum() > 0) {
                costByUser.merge(entry.userId(), cost, BigDecimal::add);
                if (task.postFlushAlertHook() != null && task.apiKey() != null) {
                    dedupAlertHooks.put(entry.userId() + ":" + task.apiKey().id(), task.postFlushAlertHook());
                }
            }
        }

        tx.executeWithoutResult(_ -> {
            for (Map.Entry<Long, BigDecimal> e : costByUser.entrySet()) {
                users.addBalance(e.getKey(), e.getValue().negate());
            }
            batchInsertLogs(resolvedLogs);
        });

        for (Runnable hook : dedupAlertHooks.values()) {
            try {
                hook.run();
            } catch (RuntimeException e) {
                log.warn("post-settle alert check failed: {}", e.getMessage());
            }
        }
    }

    private void batchInsertLogs(List<RequestLog> entries) {
        jdbc.batchUpdate(INSERT_LOG_SQL, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                RequestLog l = entries.get(i);
                ps.setObject(1, l.traceId());
                ps.setLong(2, l.userId());
                ps.setLong(3, l.apiKeyId());
                ps.setString(4, l.protocol());
                ps.setString(5, l.model());
                ps.setString(6, l.requestedModel());
                ps.setBoolean(7, l.stream());
                if (l.channelId() != null) ps.setLong(8, l.channelId());
                else ps.setNull(8, Types.BIGINT);
                ps.setString(9, l.upstreamModel());
                if (l.statusCode() != null) ps.setInt(10, l.statusCode());
                else ps.setNull(10, Types.INTEGER);
                ps.setString(11, l.error());
                ps.setString(12, json.writeValueAsString(l.attempts()));
                if (l.ttftMs() != null) ps.setInt(13, l.ttftMs());
                else ps.setNull(13, Types.INTEGER);
                ps.setInt(14, l.durationMs());
                ps.setLong(15, l.inputTokens());
                ps.setLong(16, l.outputTokens());
                ps.setLong(17, l.cacheReadTokens());
                ps.setLong(18, l.cacheWriteTokens());
                ps.setBigDecimal(19, l.cost() == null ? BigDecimal.ZERO : l.cost());
                ps.setString(20, l.systemHash());
                ps.setString(21, l.prefixHash());
                if (l.messageCount() != null) ps.setInt(22, l.messageCount());
                else ps.setNull(22, Types.INTEGER);
                ps.setString(23, l.requestPreview());
                ps.setString(24, l.fallbackFromModel());
                ps.setString(25, l.fallbackReason());
                ps.setString(26, l.clientApp());
                ps.setString(27, l.sessionId());
                if (l.customHeaders() != null && !l.customHeaders().isEmpty()) {
                    ps.setString(28, json.writeValueAsString(l.customHeaders()));
                } else {
                    ps.setNull(28, Types.VARCHAR);
                }
                ps.setString(29, l.responsePreview());
            }

            @Override
            public int getBatchSize() {
                return entries.size();
            }
        });
    }
}
