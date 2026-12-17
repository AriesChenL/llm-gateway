package com.lynn.gateway.admin;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.lynn.gateway.admin.dto.AdminTokenRequest;
import com.lynn.gateway.admin.dto.AdminTokenView;
import com.lynn.gateway.admin.dto.CreatedAdminTokenResponse;
import com.lynn.gateway.audit.AdminAuditService;
import com.lynn.gateway.cluster.ClusterBroadcaster;
import com.lynn.gateway.cluster.ClusterEvent;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.entity.AdminAccessTokenEntity;
import com.lynn.gateway.repository.AdminAccessTokenRepository;
import com.lynn.gateway.security.AdminPrincipal;
import com.lynn.gateway.security.AdminScope;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 面向外部 Agent / CLI 的受控管理访问令牌服务：
 * <ul>
 *   <li>签发前缀为 {@code agw_adm_} 的高熵随机令牌，数据库仅保存 SHA-256 哈希；</li>
 *   <li>鉴权热路径带 30 秒本地 Caffeine 缓存，后台修改/吊销后立即清缓存并通过 {@link ClusterEvent#ADMIN_TOKENS} 全集群广播；</li>
 *   <li>按分钟级节流异步刷新 {@code last_used_at}，避免高频 CLI 轮询造成写放大。</li>
 * </ul>
 */
@Service
public class AdminTokenService {
    private static final Logger log = LoggerFactory.getLogger(AdminTokenService.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String TOKEN_PREFIX_TAG = "agw_adm_";
    private static final int DISPLAY_PREFIX_LEN = 12;
    private static final long TOUCH_INTERVAL_MS = 60_000L;

    private final AdminAccessTokenRepository repo;
    private final ClusterBroadcaster broadcaster;
    private final AdminAuditService audit;
    private final TransactionTemplate tx;

    private final Cache<String, Optional<AdminPrincipal>> principalCache = Caffeine.newBuilder()
            .maximumSize(1024)
            .expireAfterWrite(Duration.ofSeconds(30))
            .build();
    private final Map<Long, Long> lastTouchAtMs = new ConcurrentHashMap<>();

    @Autowired
    public AdminTokenService(AdminAccessTokenRepository repo,
                             ClusterBroadcaster broadcaster,
                             AdminAuditService audit,
                             TransactionTemplate tx) {
        this.repo = repo;
        this.broadcaster = broadcaster == null ? _ -> {} : broadcaster;
        this.audit = audit == null ? AdminAuditService.NOOP : audit;
        this.tx = tx;
    }

    /** 按明文令牌校验并返回管理主体；不存在、已停用或已过期均返回 empty。 */
    public Optional<AdminPrincipal> authenticate(String rawToken) {
        if (rawToken == null || !rawToken.startsWith(TOKEN_PREFIX_TAG)) {
            return Optional.empty();
        }
        String hash = Hashing.sha256Hex(rawToken);
        Optional<AdminPrincipal> cached = principalCache.get(hash, _ -> loadPrincipal(hash));
        if (cached == null || cached.isEmpty()) {
            return Optional.empty();
        }
        AdminPrincipal principal = cached.get();
        if (principal.expiresAt() != null && !principal.expiresAt().toInstant().isAfter(Instant.now())) {
            principalCache.invalidate(hash);
            return Optional.empty();
        }
        touchLastUsedIfDue(principal.tokenId());
        return Optional.of(principal);
    }

    @Transactional(readOnly = true)
    public List<AdminTokenView> list() {
        return repo.findAllByOrderByIdDesc().stream().map(AdminTokenService::toView).toList();
    }

    @Transactional
    public CreatedAdminTokenResponse create(AdminTokenRequest req) {
        String name = normalizeName(req.name());
        List<String> scopes = normalizeScopes(req.scopes());
        String raw = generateToken();
        String hash = Hashing.sha256Hex(raw);
        String displayPrefix = raw.substring(0, Math.min(DISPLAY_PREFIX_LEN, raw.length()));

        AdminAccessTokenEntity saved = repo.save(new AdminAccessTokenEntity(
                name, hash, displayPrefix, scopes, req.expiresAt()));
        evictAfterCommit();
        audit.record("admin_token.create", "admin_token", Long.toString(saved.getId()),
                "签发 Agent 管理令牌「" + name + "」（" + String.join(",", scopes) + "）",
                null, toView(saved));
        return new CreatedAdminTokenResponse(
                saved.getId(), raw, displayPrefix, saved.getName(), saved.getScopes(), saved.getExpiresAt());
    }

    @Transactional
    public AdminTokenView update(long id, AdminTokenRequest req) {
        AdminAccessTokenEntity entity = repo.findById(id)
                .orElseThrow(() -> GatewayException.notFound("admin token " + id + " not found"));
        AdminTokenView before = toView(entity);
        String name = normalizeName(req.name());
        List<String> scopes = normalizeScopes(req.scopes());
        boolean enabled = req.enabled() == null ? entity.isEnabled() : req.enabled();
        entity.update(name, scopes, enabled, req.expiresAt());
        AdminAccessTokenEntity saved = repo.save(entity);
        evictAfterCommit();
        AdminTokenView after = toView(saved);
        audit.record("admin_token.update", "admin_token", Long.toString(id),
                "更新 Agent 管理令牌「" + name + "」", before, after);
        return after;
    }

    @Transactional
    public void delete(long id) {
        AdminAccessTokenEntity entity = repo.findById(id)
                .orElseThrow(() -> GatewayException.notFound("admin token " + id + " not found"));
        AdminTokenView before = toView(entity);
        repo.deleteById(id);
        lastTouchAtMs.remove(id);
        evictAfterCommit();
        audit.record("admin_token.delete", "admin_token", Long.toString(id),
                "吊销并删除 Agent 管理令牌「" + before.name() + "」", before, null);
    }

    public void evictAllLocal() {
        principalCache.invalidateAll();
    }

    /** 事务提交后再清本机缓存并广播集群，避免其他副本在提交前读回旧数据重新缓存。 */
    private void evictAfterCommit() {
        Runnable task = () -> {
            evictAllLocal();
            broadcaster.publish(ClusterEvent.ADMIN_TOKENS);
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private Optional<AdminPrincipal> loadPrincipal(String hash) {
        return repo.findByTokenHashAndEnabledTrue(hash).map(e -> new AdminPrincipal(
                false,
                e.getId(),
                e.getName(),
                Set.copyOf(e.getScopes()),
                e.getExpiresAt()));
    }

    private void touchLastUsedIfDue(Long tokenId) {
        if (tokenId == null || tx == null) return;
        long nowMs = System.currentTimeMillis();
        Long prev = lastTouchAtMs.get(tokenId);
        if (prev != null && nowMs - prev < TOUCH_INTERVAL_MS) return;
        lastTouchAtMs.put(tokenId, nowMs);
        try {
            tx.executeWithoutResult(_ -> repo.touchLastUsedAt(tokenId, OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (RuntimeException e) {
            log.debug("failed to update last_used_at for admin token {}: {}", tokenId, e.getMessage());
        }
    }

    private static String generateToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return TOKEN_PREFIX_TAG + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String normalizeName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw GatewayException.badRequest("令牌名称不能为空");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 64) {
            throw GatewayException.badRequest("令牌名称不能超过 64 个字符");
        }
        return trimmed;
    }

    private static List<String> normalizeScopes(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of(AdminScope.READ);
        }
        Set<String> valid = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) continue;
            String code = item.trim().toLowerCase(Locale.ROOT);
            if (!AdminScope.VALID.contains(code)) {
                throw GatewayException.badRequest("不支持的权限范围：" + item + "（可选：read, keys, routing, admin）");
            }
            valid.add(code);
        }
        if (valid.isEmpty()) {
            throw GatewayException.badRequest("至少需要选择一个权限范围");
        }
        return List.copyOf(valid);
    }

    private static AdminTokenView toView(AdminAccessTokenEntity e) {
        return new AdminTokenView(
                e.getId(),
                e.getName(),
                e.getTokenPrefix(),
                e.getScopes(),
                e.isEnabled(),
                e.getExpiresAt(),
                e.getLastUsedAt(),
                e.getCreatedAt());
    }
}
