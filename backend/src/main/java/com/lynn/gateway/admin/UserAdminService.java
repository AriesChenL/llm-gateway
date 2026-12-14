package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ApiKeyRequest;
import com.lynn.gateway.admin.dto.CreatedKeyResponse;
import com.lynn.gateway.admin.dto.UserRequest;
import com.lynn.gateway.catalog.CatalogChangedEvent;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.domain.ApiKeyOverview;
import com.lynn.gateway.domain.ApiKeySummary;
import com.lynn.gateway.domain.BudgetPeriod;
import com.lynn.gateway.domain.UserSummary;
import com.lynn.gateway.entity.ApiKeyEntity;
import com.lynn.gateway.entity.UserEntity;
import com.lynn.gateway.repository.AnalyticsRepository;
import com.lynn.gateway.repository.ApiKeyRepository;
import com.lynn.gateway.repository.ModelRepository;
import com.lynn.gateway.repository.UserRepository;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 用户、余额和 API Key 的管理。 */
@Service
public class UserAdminService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int KEY_PREFIX_LENGTH = 8;

    private final UserRepository users;
    private final ApiKeyRepository keys;
    private final ModelRepository models;
    private final ApplicationEventPublisher events;
    private final AnalyticsRepository analytics;

    public UserAdminService(UserRepository users, ApiKeyRepository keys, ModelRepository models,
                            ApplicationEventPublisher events, AnalyticsRepository analytics) {
        this.users = users;
        this.keys = keys;
        this.models = models;
        this.events = events;
        this.analytics = analytics;
    }

    @Transactional(readOnly = true)
    public List<UserSummary> list() {
        return users.findAll(Sort.by("id")).stream().map(UserEntity::toSummary).toList();
    }

    @Transactional
    public long create(UserRequest req) {
        return users.save(new UserEntity(req.name().trim(), req.groupRatio() == null ? BigDecimal.ONE : req.groupRatio()))
                .getId();
    }

    @Transactional
    public void update(long id, UserRequest req) {
        UserEntity user = find(id);
        user.rename(req.name().trim());
        if (req.groupRatio() != null) user.changeGroupRatio(req.groupRatio());
    }

    /** @return 充值后的余额 */
    @Transactional
    public BigDecimal topUp(long id, BigDecimal amount) {
        if (amount.signum() == 0) throw GatewayException.badRequest("amount must be non-zero");
        if (users.addBalance(id, amount) == 0) throw GatewayException.notFound("user " + id + " not found");
        return find(id).toAccount().balance();
    }

    /** 全部 Key（可按用户、关键字筛选），带最近使用时间和近 24 小时用量。 */
    @Transactional(readOnly = true)
    public List<ApiKeyOverview> keyOverview(Long userId, String search) {
        return analytics.keys(userId, search);
    }

    @Transactional(readOnly = true)
    public List<ApiKeySummary> keys(long userId) {
        return keys.findByUserIdOrderById(userId).stream().map(ApiKeyEntity::toSummary).toList();
    }

    /** 生成 Key，只存哈希和前缀，明文只在这里返回一次。 */
    @Transactional
    public CreatedKeyResponse createKey(long userId, ApiKeyRequest req) {
        find(userId);
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String key = "sk-" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        ApiKeyEntity entity = new ApiKeyEntity(userId, Hashing.sha256Hex(key),
                key.substring(0, KEY_PREFIX_LENGTH), req.name(), req.rpmLimit());
        applyGovernance(entity, req);
        ApiKeyEntity saved = keys.save(entity);
        // 新 Key 之前不可能被查过，但「查不到」也会缓存，保险起见一起清
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.API_KEYS));
        return new CreatedKeyResponse(saved.getId(), key);
    }

    /** 修改备注、限流、预算、白名单、过期时间以及启用 / 停用；提交后清掉 Key 缓存，下一个请求即生效。 */
    @Transactional
    public void updateKey(long keyId, ApiKeyRequest req) {
        ApiKeyEntity key = keys.findById(keyId).orElseThrow(() -> GatewayException.notFound("key " + keyId + " not found"));
        key.configure(req.name(), req.rpmLimit());
        applyGovernance(key, req);
        if (Boolean.TRUE.equals(req.enabled())) key.enable();
        if (Boolean.FALSE.equals(req.enabled())) key.disable();
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.API_KEYS));
    }

    @Transactional
    public void disableKey(long keyId) {
        keys.findById(keyId).ifPresent(ApiKeyEntity::disable);
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.API_KEYS));
    }

    private void applyGovernance(ApiKeyEntity entity, ApiKeyRequest req) {
        BudgetPeriod period = req.budgetUsd() == null ? null : BudgetPeriod.fromCode(req.budgetPeriod());
        String fallbackModel = req.budgetFallbackModel() == null ? null : req.budgetFallbackModel().trim();
        if (fallbackModel != null && fallbackModel.isEmpty()) fallbackModel = null;
        if (fallbackModel != null && !models.existsById(fallbackModel)) {
            throw GatewayException.badRequest("budgetFallbackModel does not exist in catalog: " + fallbackModel);
        }
        Set<String> allowed = new LinkedHashSet<>();
        if (req.allowedModels() != null) {
            for (String raw : req.allowedModels()) {
                if (raw == null) continue;
                String m = raw.trim();
                if (!m.isEmpty()) allowed.add(m);
            }
        }
        entity.configureGovernance(req.tpmLimit(), req.budgetUsd(), period, fallbackModel, allowed, req.expiresAt());
    }

    private UserEntity find(long id) {
        return users.findById(id).orElseThrow(() -> GatewayException.notFound("user " + id + " not found"));
    }
}
