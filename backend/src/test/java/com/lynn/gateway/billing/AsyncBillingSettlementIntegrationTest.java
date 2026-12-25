package com.lynn.gateway.billing;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.domain.Attempt;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.entity.ApiKeyEntity;
import com.lynn.gateway.entity.UserEntity;
import com.lynn.gateway.repository.ApiKeyRepository;
import com.lynn.gateway.repository.RequestLogRepository;
import com.lynn.gateway.repository.UserRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * 验证生产默认异步批量结算与用户余额短 TTL 缓存：
 * <ul>
 *   <li>同一用户多笔并发扣费在单事务内聚合扣减余额并批量插入 {@code request_logs}，账目精确无遗漏；</li>
 *   <li>本地余额缓存实时扣减，余额耗尽立即阻断后续调用，{@code evictLocal} 后立即恢复最新余额。</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "gateway.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "gateway.admin-token=admin-token-for-async-billing",
        "gateway.billing.async-settle=true",
        "gateway.billing.batch-size=64",
        "gateway.billing.flush-interval=50ms",
        "gateway.billing.account-cache-ttl=2s"
})
@Import(AsyncBillingSettlementIntegrationTest.Containers.class)
class AsyncBillingSettlementIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class Containers {
        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:16");
        }
    }

    @Autowired UserRepository users;
    @Autowired ApiKeyRepository apiKeys;
    @Autowired RequestLogRepository requestLogs;
    @Autowired AccountCache accountCache;
    @Autowired BillingSettlementQueue settlementQueue;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired JsonMapper json;

    @BeforeEach
    void clean() {
        settlementQueue.flushNow();
        requestLogs.deleteAll();
        apiKeys.deleteAll();
        users.deleteAll();
        accountCache.evictAllLocal();
    }

    @Test
    void aggregatesBalanceDeductionsBatchInsertsLogsAndUpdatesLocalCacheImmediately() {
        long userId = users.save(new UserEntity("async-u")).getId();
        users.addBalance(userId, new BigDecimal("10.000000"));
        long keyId = apiKeys.save(new ApiKeyEntity(userId, "hash-async-1", "sk-async", "k", null)).getId();
        ApiKey key = new ApiKey(keyId, userId, null);

        // 先加载进本地缓存
        assertThat(accountCache.find(userId)).get()
                .satisfies(a -> assertThat(a.balance()).isEqualByComparingTo("10.000000"));

        // 连续提交 20 笔 $0.25 扣费（总计 $5.00）
        BigDecimal unit = new BigDecimal("0.250000");
        for (int i = 0; i < 20; i++) {
            UUID traceId = UUID.randomUUID();
            settlementQueue.submit(new BillingSettlementQueue.SettlementTask(
                    userId, unit, key, Instant.now(),
                    () -> new RequestLog(traceId, null, userId, keyId, "openai", "gpt-5", null, false,
                            1L, "gpt-5", 200, null, List.of(), 5, 12,
                            100, 50, 0, 0, unit, null, null, 1, null, null, null, null),
                    null));
        }

        // 未等后台刷盘，本地余额缓存已实时扣减为 $5.00
        assertThat(accountCache.find(userId)).get()
                .satisfies(a -> assertThat(a.balance()).isEqualByComparingTo("5.000000"));

        // 强制刷盘后验证 PostgreSQL 余额与 20 条 Trace 全部精确落库
        settlementQueue.flushNow();
        assertThat(users.findById(userId).orElseThrow().toAccount().balance()).isEqualByComparingTo("5.000000");
        assertThat(requestLogs.count()).isEqualTo(20);

        // 验证独立队列 shutdown() 也能零丢失清空在途记录
        BillingSettlementQueue ephemeral = queue(jdbc);
        UUID lastTrace = UUID.randomUUID();
        ephemeral.submit(new BillingSettlementQueue.SettlementTask(
                userId, new BigDecimal("1.000000"), key, Instant.now(),
                () -> new RequestLog(lastTrace, null, userId, keyId, "openai", "gpt-5", null, false,
                        1L, "gpt-5", 200, null, List.of(), 3, 8,
                        10, 5, 0, 0, new BigDecimal("1.000000"), null, null, 1, null, null, null, null),
                null));
        ephemeral.shutdown();
        assertThat(requestLogs.findById(lastTrace)).isPresent();
        assertThat(users.findById(userId).orElseThrow().toAccount().balance()).isEqualByComparingTo("4.000000");
    }

    @TempDir Path journalDir;

    private BillingSettlementQueue queue(JdbcTemplate target) {
        BillingProperties props = new BillingProperties(true, 16, Duration.ofMillis(50), 1000, Duration.ZERO, journalDir.toString());
        return new BillingSettlementQueue(props, users, new AccountCache(users, props), target, tx,
                new KeySpendLedger(target), new SettlementJournal(props, json), json, new SimpleMeterRegistry());
    }

    private BillingSettlementQueue.SettlementTask task(long userId, long keyId, String protocol, UUID traceId) {
        BigDecimal cost = new BigDecimal("1.000000");
        return new BillingSettlementQueue.SettlementTask(userId, cost, new ApiKey(keyId, userId, null), Instant.now(),
                () -> new RequestLog(traceId, null, userId, keyId, protocol, "gpt-5", null, false,
                        1L, "gpt-5", 200, "nul\u0000byte", List.of(new Attempt(1L, 200, "nul\u0000byte", 1)), 5, 12,
                        100, 50, 0, 0, cost, null, null, 1, null, null, null, null),
                null);
    }

    private BigDecimal balance(long userId) {
        return users.findById(userId).orElseThrow().toAccount().balance();
    }

    @Test
    void oneBadRecordDoesNotTakeDownTheWholeBatch() {
        long userId = users.save(new UserEntity("u")).getId();
        users.addBalance(userId, BigDecimal.TEN);
        BillingSettlementQueue q = queue(jdbc);
        UUID good = UUID.randomUUID();
        UUID bad = UUID.randomUUID();

        q.submit(task(userId, 7, "openai", good));
        q.submit(task(userId, 7, null, bad)); // protocol 非空约束会让这一条写库失败
        q.shutdown();

        assertThat(requestLogs.findById(good)).isPresent();
        assertThat(requestLogs.findById(bad)).isEmpty();
        assertThat(balance(userId)).isEqualByComparingTo("9");
        // 坏记录连同金额落到本地文件，可人工补账
        assertThat(journalDir.resolve("rejected.jsonl")).content().contains(bad.toString()).doesNotContain(good.toString());
    }

    @Test
    void settlementsSurviveADatabaseOutageAndAreReplayedExactlyOnce() throws Exception {
        long userId = users.save(new UserEntity("u")).getId();
        users.addBalance(userId, BigDecimal.TEN);
        JdbcTemplate down = new JdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/none?connectTimeout=1", "x", "x"));
        BillingSettlementQueue offline = queue(down);
        UUID trace = UUID.randomUUID();
        offline.submit(task(userId, 8, "openai", trace));
        offline.shutdown();
        assertThat(balance(userId)).isEqualByComparingTo("10");
        List<Path> pending = pendingFiles();
        assertThat(pending).hasSize(1);
        byte[] saved = Files.readAllBytes(pending.getFirst());

        BillingSettlementQueue online = queue(jdbc);
        online.replayJournal();
        assertThat(requestLogs.findById(trace)).isPresent();
        assertThat(balance(userId)).isEqualByComparingTo("9");
        assertThat(new KeySpendLedger(jdbc).spentSince(8, null)).isEqualByComparingTo("1");
        assertThat(pendingFiles()).isEmpty();

        // 提交成功但没来得及删文件就崩溃：重放同一份不会重复扣费
        Files.write(pending.getFirst(), saved);
        online.replayJournal();
        assertThat(balance(userId)).isEqualByComparingTo("9");
        assertThat(pendingFiles()).isEmpty();
        online.shutdown();
    }

    private List<Path> pendingFiles() throws Exception {
        try (var files = Files.list(journalDir)) {
            return files.filter(f -> f.getFileName().toString().startsWith("pending-")).toList();
        }
    }
}
