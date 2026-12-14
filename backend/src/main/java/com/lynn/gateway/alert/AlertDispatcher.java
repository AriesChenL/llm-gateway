package com.lynn.gateway.alert;

import com.lynn.gateway.admin.dto.AlertTestResult;
import com.lynn.gateway.admin.dto.AlertWebhookRequest;
import com.lynn.gateway.admin.dto.AlertWebhookView;
import com.lynn.gateway.audit.AdminAuditService;
import com.lynn.gateway.cluster.ClusterBroadcaster;
import com.lynn.gateway.cluster.ClusterEvent;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.entity.AlertWebhookEntity;
import com.lynn.gateway.repository.AlertWebhookRepository;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 告警 Webhook 管理与异步派发服务：
 * <ul>
 *   <li>通过 {@link AlertWebhookFormatter} 策略注册表支持飞书、企业微信、Slack、Discord 与自定义签名 JSON Webhook（可按需扩展新渠道）</li>
 *   <li>已启用通道列表带 30 秒本地缓存与集群失效广播，未配置告警时主链路零额外数据库查询</li>
 *   <li>通过虚拟线程 + 并发信号量背压异步投递，绝不阻塞模型转发与计费主链路</li>
 *   <li>冷却去重委托给 {@link AlertCooldownStore}（单机带容量淘汰，Redis 模式多副本共享去重）</li>
 * </ul>
 */
@Service
public class AlertDispatcher implements AlertPublisher {
    private static final Logger log = LoggerFactory.getLogger(AlertDispatcher.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration CACHE_TTL = Duration.ofSeconds(30);
    private static final int MAX_CONCURRENT_DELIVERIES = 32;
    private static final int MAX_ERROR_LEN = 512;

    private record EnabledHooksSnapshot(
            List<AlertWebhookEntity> hooks,
            Set<AlertEventType> subscribedTypes,
            Instant loadedAt) {
        boolean isFresh(Instant now) {
            return Duration.between(loadedAt, now).compareTo(CACHE_TTL) < 0;
        }
    }

    private final AlertWebhookRepository repo;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final AlertCooldownStore cooldownStore;
    private final ClusterBroadcaster broadcaster;
    private final AlertWebhookFormatter formatter;
    private final AdminAuditService audit;
    private final HttpClient httpClient;
    private final ExecutorService executor;
    private final Semaphore deliveryPermits = new Semaphore(MAX_CONCURRENT_DELIVERIES);
    private volatile EnabledHooksSnapshot enabledCache;

    public AlertDispatcher(AlertWebhookRepository repo, TransactionTemplate tx, JsonMapper json,
                           AlertCooldownStore cooldownStore, ClusterBroadcaster broadcaster,
                           List<AlertChannelFormatter> customFormatters, AdminAuditService audit) {
        this.repo = repo;
        this.tx = tx;
        this.json = json;
        this.cooldownStore = cooldownStore;
        this.broadcaster = broadcaster;
        this.formatter = new AlertWebhookFormatter(customFormatters);
        this.audit = audit == null ? AdminAuditService.NOOP : audit;
        this.httpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
        httpClient.close();
    }

    /** 仅清理本实例的告警通道本地缓存（供跨实例广播监听回调使用，避免循环广播）。 */
    public void evictLocalCache() {
        enabledCache = null;
    }

    // ---------- 管理端 CRUD 与手动测试 ----------

    @Transactional(readOnly = true)
    public List<AlertWebhookView> list() {
        return repo.findAllByOrderByIdDesc().stream().map(AlertWebhookView::of).toList();
    }

    @Transactional
    public AlertWebhookView create(AlertWebhookRequest req) {
        String provider = AlertProvider.fromCode(req.provider()).code();
        String url = validateUrl(req.url());
        List<String> events = validateEvents(req.events());
        String secret = req.secret() == null || req.secret().isBlank() ? null : req.secret().trim();
        BigDecimal threshold = req.lowBalanceThreshold() == null ? new BigDecimal("5.000000") : req.lowBalanceThreshold();
        int cooldown = req.cooldownSeconds() == null ? 300 : req.cooldownSeconds();
        boolean enabled = req.enabled() == null || req.enabled();

        AlertWebhookEntity saved = repo.save(new AlertWebhookEntity(
                req.name().trim(), provider, url, secret, events, threshold, cooldown, enabled));
        invalidateAfterCommit();
        AlertWebhookView view = AlertWebhookView.of(saved);
        audit.record("alert_webhook.create", "alert_webhook", Long.toString(saved.getId()),
                "创建告警通道「" + view.name() + "」（" + provider + "）", null, view);
        return view;
    }

    @Transactional
    public AlertWebhookView update(long id, AlertWebhookRequest req) {
        AlertWebhookEntity entity = repo.findById(id)
                .orElseThrow(() -> GatewayException.notFound("alert webhook " + id));
        AlertWebhookView before = AlertWebhookView.of(entity);
        String provider = AlertProvider.fromCode(req.provider()).code();
        String url = validateUrl(req.url());
        List<String> events = validateEvents(req.events());
        BigDecimal threshold = req.lowBalanceThreshold() == null ? new BigDecimal("5.000000") : req.lowBalanceThreshold();
        int cooldown = req.cooldownSeconds() == null ? 300 : req.cooldownSeconds();
        boolean enabled = req.enabled() == null ? entity.isEnabled() : req.enabled();

        entity.update(req.name().trim(), provider, url, req.secret(), Boolean.TRUE.equals(req.clearSecret()),
                events, threshold, cooldown, enabled);
        AlertWebhookView view = AlertWebhookView.of(repo.save(entity));
        invalidateAfterCommit();
        audit.record("alert_webhook.update", "alert_webhook", Long.toString(id),
                "更新告警通道「" + view.name() + "」", before, view);
        return view;
    }

    @Transactional
    public void delete(long id) {
        AlertWebhookEntity entity = repo.findById(id)
                .orElseThrow(() -> GatewayException.notFound("alert webhook " + id));
        AlertWebhookView before = AlertWebhookView.of(entity);
        repo.deleteById(id);
        invalidateAfterCommit();
        audit.record("alert_webhook.delete", "alert_webhook", Long.toString(id),
                "删除告警通道「" + before.name() + "」", before, null);
    }

    /** 同步发送一条测试告警消息，返回真实 HTTP 状态码、耗时与结果说明。 */
    public AlertTestResult sendTest(long id) {
        AlertWebhookEntity entity = repo.findById(id)
                .orElseThrow(() -> GatewayException.notFound("alert webhook " + id));
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("告警通道", entity.getName());
        fields.put("协议类型", AlertProvider.fromCode(entity.getProvider()).label());
        fields.put("冷却时长", entity.getCooldownSeconds() + " 秒");
        AlertEvent sample = new AlertEvent(
                AlertEventType.CHANNEL_RECOVERED,
                "test:" + id,
                "测试告警通知连通性",
                "这是一条来自 LLM Gateway 控制台的测试消息，收到即说明 Webhook 地址与签名配置正常。",
                fields,
                Instant.now());
        return deliverNow(entity, sample);
    }

    // ---------- 运行时异步告警派发 ----------

    @Override
    public boolean hasSubscribers(AlertEventType type) {
        if (type == null) return false;
        return loadEnabledSnapshot().subscribedTypes().contains(type);
    }

    @Override
    public void publish(AlertEvent event) {
        if (event == null || !hasSubscribers(event.type())) return;
        executor.execute(() -> dispatchAsync(event));
    }

    @Override
    public void checkUserLowBalance(long userId, String userName, BigDecimal currentBalance) {
        if (currentBalance == null || !hasSubscribers(AlertEventType.USER_LOW_BALANCE)) return;
        executor.execute(() -> {
            try {
                for (AlertWebhookEntity hook : loadEnabledSnapshot().hooks()) {
                    if (!hook.getEvents().contains(AlertEventType.USER_LOW_BALANCE.code())) continue;
                    BigDecimal threshold = hook.getLowBalanceThreshold();
                    if (threshold == null || currentBalance.compareTo(threshold) > 0) continue;
                    String display = userName == null || userName.isBlank() ? "用户 #" + userId : userName;
                    Map<String, String> fields = new LinkedHashMap<>();
                    fields.put("用户", display + " (#" + userId + ")");
                    fields.put("当前余额", "$" + currentBalance.stripTrailingZeros().toPlainString());
                    fields.put("预警阈值", "$" + threshold.stripTrailingZeros().toPlainString());
                    AlertEvent ev = new AlertEvent(
                            AlertEventType.USER_LOW_BALANCE,
                            "user:" + userId,
                            "用户余额低于预警阈值：" + display,
                            "当前余额已降至 $" + currentBalance.stripTrailingZeros().toPlainString() + "，请及时充值以免影响调用",
                            fields,
                            Instant.now());
                    if (allowByCooldown(hook, ev)) {
                        deliverWithBackpressure(hook, ev);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("failed to evaluate low balance alert for user {}: {}", userId, e.getMessage());
            }
        });
    }

    private void dispatchAsync(AlertEvent event) {
        try {
            for (AlertWebhookEntity hook : loadEnabledSnapshot().hooks()) {
                if (!hook.getEvents().contains(event.type().code())) continue;
                if (!allowByCooldown(hook, event)) continue;
                deliverWithBackpressure(hook, event);
            }
        } catch (RuntimeException e) {
            log.warn("alert dispatch failed for {}: {}", event.type().code(), e.getMessage());
        }
    }

    private EnabledHooksSnapshot loadEnabledSnapshot() {
        Instant now = Instant.now();
        EnabledHooksSnapshot snap = enabledCache;
        if (snap != null && snap.isFresh(now)) {
            return snap;
        }
        List<AlertWebhookEntity> hooks = List.copyOf(repo.findByEnabledTrue());
        EnumSet<AlertEventType> types = EnumSet.noneOf(AlertEventType.class);
        for (AlertWebhookEntity hook : hooks) {
            for (String code : hook.getEvents()) {
                try {
                    types.add(AlertEventType.fromCode(code));
                } catch (RuntimeException ignored) {
                    // 忽略无法识别的历史事件码
                }
            }
        }
        EnabledHooksSnapshot refreshed = new EnabledHooksSnapshot(hooks, Set.copyOf(types), now);
        enabledCache = refreshed;
        return refreshed;
    }

    private void invalidateAfterCommit() {
        Runnable action = () -> {
            evictLocalCache();
            broadcaster.publish(ClusterEvent.ALERT_WEBHOOKS);
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private boolean allowByCooldown(AlertWebhookEntity hook, AlertEvent event) {
        int cd = hook.getCooldownSeconds();
        if (cd <= 0) return true;
        String key = hook.getId() + ":" + event.type().code() + ":" + event.targetKey();
        return cooldownStore.tryAcquire(key, cd);
    }

    private void deliverWithBackpressure(AlertWebhookEntity hook, AlertEvent event) {
        if (!deliveryPermits.tryAcquire()) {
            log.warn("alert delivery backpressure active (max={}), dropping {} for webhook {}",
                    MAX_CONCURRENT_DELIVERIES, event.type().code(), hook.getId());
            return;
        }
        try {
            deliverNow(hook, event);
        } finally {
            deliveryPermits.release();
        }
    }

    private AlertTestResult deliverNow(AlertWebhookEntity hook, AlertEvent event) {
        long start = System.nanoTime();
        AlertProvider provider = AlertProvider.fromCode(hook.getProvider());
        AlertWebhookFormatter.FormattedPayload payload = formatter.formatEvent(provider, event, hook.getSecret(), json);

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(hook.getUrl()))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("User-Agent", "llm-gateway-alert/1.0")
                .POST(HttpRequest.BodyPublishers.ofString(payload.body(), StandardCharsets.UTF_8));
        payload.extraHeaders().forEach(reqBuilder::header);

        int statusCode = 0;
        String errMsg = null;
        boolean ok = false;
        try {
            HttpResponse<String> res = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            statusCode = res.statusCode();
            if (statusCode >= 200 && statusCode < 300) {
                ok = true;
            } else {
                errMsg = truncate("HTTP " + statusCode + ": " + (res.body() == null ? "" : res.body().trim()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            errMsg = "请求被中断";
        } catch (IOException | IllegalArgumentException e) {
            errMsg = truncate(e.getMessage() != null ? e.getMessage() : e.toString());
        }

        long latencyMs = Math.max(0, (System.nanoTime() - start) / 1_000_000);
        int finalStatus = statusCode;
        String finalErr = errMsg;
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        tx.executeWithoutResult(_ -> repo.findById(hook.getId()).ifPresent(e -> {
            e.recordDelivery(now, finalStatus == 0 ? null : finalStatus, finalErr);
            repo.save(e);
        }));

        if (!ok) {
            log.warn("alert webhook {} ({}) delivery failed: {}", hook.getId(), hook.getName(), finalErr);
        }
        return new AlertTestResult(ok, statusCode, latencyMs, ok ? "投递成功" : (errMsg == null ? "投递失败" : errMsg));
    }

    private static String validateUrl(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getHost().isBlank()) {
                throw GatewayException.badRequest("Webhook URL 必须是合法的 http 或 https 地址");
            }
            return trimmed;
        } catch (IllegalArgumentException e) {
            throw GatewayException.badRequest("Webhook URL 格式不合法");
        }
    }

    private static List<String> validateEvents(List<String> rawEvents) {
        Set<String> valid = new LinkedHashSet<>();
        for (String raw : rawEvents) {
            valid.add(AlertEventType.fromCode(raw).code());
        }
        return List.copyOf(valid);
    }

    private static String truncate(String s) {
        if (s == null || s.length() <= MAX_ERROR_LEN) return s;
        return s.substring(0, MAX_ERROR_LEN);
    }
}
