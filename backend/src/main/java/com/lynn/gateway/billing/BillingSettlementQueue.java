package com.lynn.gateway.billing;

import com.lynn.gateway.billing.KeySpendLedger.KeyDay;
import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.repository.UserRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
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
 *   <li>数据库不可用时整批写入 {@link SettlementJournal}，恢复后重放；同一条 trace 只扣一次；</li>
 *   <li>个别记录写不进去只隔离这一条，不影响同批其他人；</li>
 *   <li>{@link #shutdown()} 优雅停机时清空全部在途任务。进程被强杀时，内存里尚未落库的记录（通常不到一秒）会丢失。</li>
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
                session_id, custom_headers, response_preview, usage_estimated, created_at
            ) values (
                ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, cast(? as jsonb), ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?,
                ?, cast(? as jsonb), ?, ?, coalesce(cast(? as timestamptz), now())
            )""";
    /** 数据库刚失败过时，这段时间内直接落盘，不再逐批等连接超时。 */
    private static final Duration DOWN_COOLDOWN = Duration.ofSeconds(5);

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

        /** 提前算好日志，不再持有请求体，避免写库变慢时请求体堆在内存里。 */
        SettlementTask resolved() {
            RequestLog entry = logSupplier.get();
            return new SettlementTask(userId, cost, apiKey, startedAt, () -> entry, postFlushAlertHook);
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
    private final KeySpendLedger ledger;
    private final SettlementJournal journal;
    private final JsonMapper json;
    private final Counter journaled;
    private final Counter rejected;
    private volatile long downUntilNanos = System.nanoTime();
    private final LinkedBlockingQueue<SettlementTask> queue;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Thread worker;

    public BillingSettlementQueue(BillingProperties props, UserRepository users, AccountCache accountCache,
                                  JdbcTemplate jdbc, TransactionTemplate tx, KeySpendLedger ledger,
                                  SettlementJournal journal, JsonMapper json, MeterRegistry metrics) {
        this.props = props == null ? BillingProperties.defaults() : props;
        this.users = users;
        this.accountCache = accountCache;
        this.jdbc = jdbc;
        this.tx = tx;
        this.ledger = ledger;
        this.journal = journal;
        this.json = json;
        this.queue = new LinkedBlockingQueue<>(this.props.queueCapacity());
        this.journaled = Counter.builder("gateway_billing_journaled_total")
                .description("Settlements written to the local journal because the database was unavailable").register(metrics);
        this.rejected = Counter.builder("gateway_billing_rejected_total")
                .description("Settlements the database refused; they need manual reconciliation").register(metrics);
        Gauge.builder("gateway_billing_queue_size", queue, LinkedBlockingQueue::size)
                .description("Settlements waiting to be written").register(metrics);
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
        if (queue.size() > props.batchSize() * 2) task = task.resolved();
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
            // 不能 interrupt：会打断正在进行的写库或落盘；循环最多 200ms 就会看到 running=false
            try {
                worker.join(30_000);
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
            } catch (Throwable e) {
                // 包括 OutOfMemoryError：这个线程一旦退出，后面的结算就没人处理了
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
        List<RequestLog> logs = new ArrayList<>(tasks.size());
        Map<String, Runnable> dedupAlertHooks = new LinkedHashMap<>();
        for (SettlementTask task : tasks) {
            RequestLog entry;
            try {
                entry = task.logSupplier().get();
            } catch (RuntimeException e) {
                log.error("cannot build trace for user {}, cost {} not charged", task.userId(), task.cost(), e);
                rejected.increment();
                continue;
            }
            logs.add(entry);
            if (entry.cost() != null && entry.cost().signum() > 0
                    && task.postFlushAlertHook() != null && task.apiKey() != null) {
                dedupAlertHooks.put(entry.userId() + ":" + task.apiKey().id(), task.postFlushAlertHook());
            }
        }
        List<RequestLog> unsaved = persist(logs, false);
        if (!unsaved.isEmpty()) {
            journalPending(unsaved);
            return;
        }
        for (Runnable hook : dedupAlertHooks.values()) {
            try {
                hook.run();
            } catch (RuntimeException e) {
                log.warn("post-settle alert check failed: {}", e.getMessage());
            }
        }
    }

    /**
     * 写库并扣费。整批失败但数据库正常时逐条写，把写不进去的单独隔离。
     *
     * @param maybeStored 这些记录可能已经提交过（重放或提交结果未知），需要先排除，避免重复扣费
     * @return 因数据库不可用而没写进去的记录，由调用方落盘或保留
     */
    private List<RequestLog> persist(List<RequestLog> logs, boolean maybeStored) {
        if (logs.isEmpty()) return logs;
        if (coolingDown()) return logs;
        if (tryWrite(logs, maybeStored) == null) return List.of();
        for (int i = 0; i < logs.size(); i++) {
            if (!databaseUp()) return logs.subList(i, logs.size());
            RuntimeException failure = tryWrite(List.of(logs.get(i)), true);
            if (failure == null) continue;
            if (!databaseUp()) return logs.subList(i, logs.size());
            reject(logs.get(i), failure);
        }
        return List.of();
    }

    private boolean coolingDown() {
        return System.nanoTime() - downUntilNanos < 0;
    }

    private RuntimeException tryWrite(List<RequestLog> logs, boolean maybeStored) {
        try {
            tx.executeWithoutResult(_ -> write(maybeStored ? withoutStored(logs) : logs));
            return null;
        } catch (RuntimeException e) {
            log.warn("billing settlement write failed for {} items: {}", logs.size(), e.toString());
            return e;
        }
    }

    private void write(List<RequestLog> logs) {
        if (logs.isEmpty()) return;
        Map<Long, BigDecimal> costByUser = new TreeMap<>();
        Map<KeyDay, BigDecimal> costByKeyDay = new TreeMap<>(
                Comparator.comparingLong(KeyDay::apiKeyId).thenComparing(KeyDay::day));
        for (RequestLog entry : logs) {
            if (entry.cost() == null || entry.cost().signum() <= 0) continue;
            costByUser.merge(entry.userId(), entry.cost(), BigDecimal::add);
            OffsetDateTime at = entry.createdAt() != null ? entry.createdAt() : OffsetDateTime.now();
            costByKeyDay.merge(new KeyDay(entry.apiKeyId(), at.withOffsetSameInstant(ZoneOffset.UTC).toLocalDate()),
                    entry.cost(), BigDecimal::add);
        }
        costByUser.forEach((userId, cost) -> users.addBalance(userId, cost.negate()));
        if (!costByKeyDay.isEmpty()) ledger.add(List.copyOf(costByKeyDay.entrySet()));
        batchInsertLogs(logs);
    }

    private List<RequestLog> withoutStored(List<RequestLog> logs) {
        Set<UUID> stored = new HashSet<>(jdbc.query("select trace_id from request_logs where trace_id = any(?)",
                (rs, _) -> rs.getObject(1, UUID.class), (Object) logs.stream().map(RequestLog::traceId).toArray(UUID[]::new)));
        return logs.stream().filter(l -> !stored.contains(l.traceId())).toList();
    }

    private boolean databaseUp() {
        if (coolingDown()) return false;
        try {
            jdbc.queryForObject("select 1", Integer.class);
            return true;
        } catch (RuntimeException e) {
            downUntilNanos = System.nanoTime() + DOWN_COOLDOWN.toNanos();
            return false;
        }
    }

    private void journalPending(List<RequestLog> logs) {
        try {
            journal.savePending(logs);
            journaled.increment(logs.size());
            log.error("database unavailable, {} settlements saved to the local journal for replay", logs.size());
        } catch (IOException | RuntimeException e) {
            for (RequestLog l : logs) logLost(l, e);
        }
    }

    private void reject(RequestLog entry, RuntimeException cause) {
        rejected.increment();
        try {
            journal.saveRejected(entry);
            log.error("settlement refused by database, saved to rejected.jsonl: trace {}, user {}, cost {}",
                    entry.traceId(), entry.userId(), entry.cost(), cause);
        } catch (IOException | RuntimeException e) {
            logLost(entry, e);
        }
    }

    /** 连磁盘都写不进去时的最后手段：把补账需要的信息写进日志。 */
    private void logLost(RequestLog l, Exception cause) {
        log.error("SETTLEMENT LOST: trace {}, user {}, key {}, model {}, cost {}",
                l.traceId(), l.userId(), l.apiKeyId(), l.model(), l.cost(), cause);
    }

    /** 定期重放数据库故障期间暂存的结算。 */
    @Scheduled(initialDelay = 5_000, fixedDelay = 10_000)
    void replayJournal() {
        for (Path file : journal.pending()) {
            if (!databaseUp()) return;
            List<RequestLog> logs;
            try {
                logs = journal.read(file);
            } catch (IOException | RuntimeException e) {
                log.error("cannot read settlement journal {}, left in place for manual handling", file, e);
                continue;
            }
            // 没写完就保留原文件下次再来；重复重放由 trace_id 去重
            if (!persist(logs, true).isEmpty()) return;
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                log.warn("cannot delete replayed settlement journal {}", file, e);
            }
            log.info("replayed {} settlements from {}", logs.size(), file.getFileName());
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
                ps.setBoolean(30, l.usageEstimated());
                ps.setObject(31, l.createdAt());
            }

            @Override
            public int getBatchSize() {
                return entries.size();
            }
        });
    }
}
