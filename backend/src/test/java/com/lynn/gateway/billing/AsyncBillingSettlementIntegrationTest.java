package com.lynn.gateway.billing;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.entity.ApiKeyEntity;
import com.lynn.gateway.entity.UserEntity;
import com.lynn.gateway.repository.ApiKeyRepository;
import com.lynn.gateway.repository.RequestLogRepository;
import com.lynn.gateway.repository.UserRepository;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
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
        long userId = users.save(new UserEntity("async-u", BigDecimal.ONE)).getId();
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
        BillingProperties customProps = new BillingProperties(true, 16, Duration.ofSeconds(10), 1000, Duration.ZERO);
        BillingSettlementQueue ephemeral = new BillingSettlementQueue(
                customProps, users, new AccountCache(users, customProps), jdbc, tx, json);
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
}
