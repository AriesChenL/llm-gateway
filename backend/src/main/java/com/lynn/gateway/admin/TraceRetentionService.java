package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.TraceRetentionRequest;
import com.lynn.gateway.admin.dto.TraceRetentionView;
import com.lynn.gateway.audit.AdminAuditService;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.entity.TraceRetentionEntity;
import com.lynn.gateway.repository.RequestLogRepository;
import com.lynn.gateway.repository.TraceRetentionRepository;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Trace 两级自动留存与分批清理服务：
 * <ul>
 *   <li>一级清理：到期仅清空 {@code request_preview} 大文本，保留前缀哈希、Token 与费用统计</li>
 *   <li>二级清理：超过整表保留期的历史 Trace 按小批次删除，防止 PostgreSQL 膨胀及长事务阻塞转发</li>
 *   <li>多实例协同：通过 PostgreSQL 会话级 advisory lock 保证多副本定时任务互斥执行，避免锁竞争与重复清理</li>
 * </ul>
 */
@Service
public class TraceRetentionService {
    private static final Logger log = LoggerFactory.getLogger(TraceRetentionService.class);
    static final int BATCH_SIZE = 5000;
    /** 单次清理最长时长；没清完的下一轮继续。 */
    private static final Duration MAX_RUN = Duration.ofMinutes(15);
    private static final long ADVISORY_LOCK_KEY = 762_849_103L;

    private final TraceRetentionRepository settingsRepo;
    private final RequestLogRepository logRepo;
    private final TransactionTemplate tx;
    private final JdbcTemplate jdbc;
    private final AdminAuditService audit;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public TraceRetentionService(TraceRetentionRepository settingsRepo, RequestLogRepository logRepo,
                                 TransactionTemplate tx, JdbcTemplate jdbc, AdminAuditService audit) {
        this.settingsRepo = settingsRepo;
        this.logRepo = logRepo;
        this.tx = tx;
        this.jdbc = jdbc;
        this.audit = audit == null ? AdminAuditService.NOOP : audit;
    }

    @Transactional(readOnly = true)
    public TraceRetentionView get() {
        return loadView();
    }

    @Transactional
    public TraceRetentionView update(TraceRetentionRequest req) {
        if (req.previewRetentionDays() != null && req.logRetentionDays() != null
                && req.previewRetentionDays() > req.logRetentionDays()) {
            throw GatewayException.badRequest("请求快照保留天数不能大于完整 Trace 保留天数");
        }
        TraceRetentionEntity s = settingsRepo.findById(TraceRetentionEntity.ID)
                .orElseGet(TraceRetentionEntity::defaults);
        TraceRetentionView before = toView(s);
        s.updatePolicy(req.previewRetentionDays(), req.logRetentionDays(), req.autoCleanupEnabled());
        settingsRepo.save(s);
        TraceRetentionView after = toView(s);
        audit.record("trace_retention.update", "trace_retention", "global",
                "更新 Trace 两级留存策略", before, after);
        return after;
    }

    /** 每小时检查一次；仅在开启自动清理时执行，单机与多实例均防并发重入。 */
    @Scheduled(fixedDelayString = "1h", initialDelayString = "2m")
    public void scheduledCleanup() {
        TraceRetentionEntity s = settingsRepo.findById(TraceRetentionEntity.ID)
                .orElseGet(TraceRetentionEntity::defaults);
        if (!s.isAutoCleanupEnabled()) return;
        runCleanup();
    }

    /** 立即执行一次两级分批清理，并返回清理后的最新统计视图。 */
    public TraceRetentionView runCleanup() {
        if (!running.compareAndSet(false, true)) {
            return tx.execute(_ -> loadView());
        }
        try {
            return jdbc.execute((ConnectionCallback<TraceRetentionView>) conn -> {
                boolean locked;
                try (PreparedStatement lockStmt = conn.prepareStatement("select pg_try_advisory_lock(?)")) {
                    lockStmt.setLong(1, ADVISORY_LOCK_KEY);
                    try (ResultSet rs = lockStmt.executeQuery()) {
                        locked = rs.next() && rs.getBoolean(1);
                    }
                }
                if (!locked) {
                    log.debug("trace retention cleanup skipped: another instance holds advisory lock");
                    return tx.execute(_ -> loadView());
                }
                try {
                    return executeCleanupBatches();
                } finally {
                    try (PreparedStatement unlockStmt = conn.prepareStatement("select pg_advisory_unlock(?)")) {
                        unlockStmt.setLong(1, ADVISORY_LOCK_KEY);
                        unlockStmt.execute();
                    } catch (Exception e) {
                        log.warn("failed to release trace retention advisory lock: {}", e.getMessage());
                    }
                }
            });
        } finally {
            running.set(false);
        }
    }

    private TraceRetentionView executeCleanupBatches() {
        TraceRetentionEntity policy = settingsRepo.findById(TraceRetentionEntity.ID)
                .orElseGet(TraceRetentionEntity::defaults);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        long previewsCleared = 0;
        if (policy.getPreviewRetentionDays() != null) {
            OffsetDateTime cutoff = now.minusDays(policy.getPreviewRetentionDays());
            previewsCleared = executeBatched(() -> logRepo.clearExpiredPreviewsBatch(cutoff, BATCH_SIZE));
        }

        long logsDeleted = 0;
        if (policy.getLogRetentionDays() != null) {
            OffsetDateTime cutoff = now.minusDays(policy.getLogRetentionDays());
            logsDeleted = executeBatched(() -> logRepo.deleteExpiredLogsBatch(cutoff, BATCH_SIZE));
        }

        long finalPreviews = previewsCleared;
        long finalDeleted = logsDeleted;
        TraceRetentionView view = tx.execute(_ -> {
            TraceRetentionEntity entity = settingsRepo.findById(TraceRetentionEntity.ID)
                    .orElseGet(TraceRetentionEntity::defaults);
            entity.recordCleanup(now, finalPreviews, finalDeleted);
            settingsRepo.save(entity);
            TraceRetentionView updatedView = toView(entity);
            if (finalPreviews > 0 || finalDeleted > 0) {
                audit.record("trace_retention.cleanup", "trace_retention", "global",
                        String.format("执行 Trace 留存清理：清空快照 %d 条，删除历史 Trace %d 条",
                                finalPreviews, finalDeleted),
                        null, updatedView);
            }
            return updatedView;
        });
        if (previewsCleared > 0 || logsDeleted > 0) {
            log.info("trace retention cleanup finished: previewsCleared={}, logsDeleted={}",
                    previewsCleared, logsDeleted);
        }
        return view;
    }

    private TraceRetentionView loadView() {
        TraceRetentionEntity s = settingsRepo.findById(TraceRetentionEntity.ID)
                .orElseGet(TraceRetentionEntity::defaults);
        return toView(s);
    }

    private long executeBatched(BatchStep step) {
        long total = 0;
        long deadline = System.nanoTime() + MAX_RUN.toNanos();
        while (System.nanoTime() - deadline < 0) {
            Integer affected = tx.execute(_ -> step.run());
            int n = affected == null ? 0 : affected;
            total += n;
            if (n < BATCH_SIZE) break;
        }
        return total;
    }

    private TraceRetentionView toView(TraceRetentionEntity s) {
        return new TraceRetentionView(
                s.getPreviewRetentionDays(),
                s.getLogRetentionDays(),
                s.isAutoCleanupEnabled(),
                s.getLastCleanupAt(),
                s.getLastPreviewsCleared(),
                s.getLastLogsDeleted(),
                logRepo.count(),
                logRepo.countByRequestPreviewIsNotNull(),
                logRepo.findOldestCreatedAt());
    }

    @FunctionalInterface
    private interface BatchStep {
        int run();
    }
}
