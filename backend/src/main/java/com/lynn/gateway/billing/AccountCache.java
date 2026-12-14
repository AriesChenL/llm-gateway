package com.lynn.gateway.billing;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.lynn.gateway.domain.Account;
import com.lynn.gateway.entity.UserEntity;
import com.lynn.gateway.repository.UserRepository;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 用户账户（余额与倍率）极短 TTL 本地缓存：
 * <ul>
 *   <li>避免转发热路径每次请求都同步 {@code SELECT users}；</li>
 *   <li>单次请求结算后即时在本地扣减缓存余额，保证余额耗尽时后续请求立即被 402 拦截；</li>
 *   <li>管理员充值、冲正或修改倍率后事务提交即失效，并通过 {@code ClusterEvent.USERS} 广播全集群。</li>
 * </ul>
 */
@Component
@EnableConfigurationProperties(BillingProperties.class)
public class AccountCache {
    private static final long MAX_SIZE = 100_000;

    private final UserRepository users;
    private final Cache<Long, Optional<Account>> cache;

    public AccountCache(UserRepository users) {
        this(users, BillingProperties.syncDefaults());
    }

    @Autowired
    public AccountCache(UserRepository users, BillingProperties props) {
        this.users = users;
        Duration ttl = props == null ? Duration.ZERO : props.accountCacheTtl();
        this.cache = ttl.isZero() || ttl.isNegative()
                ? null
                : Caffeine.newBuilder().maximumSize(MAX_SIZE).expireAfterWrite(ttl).build();
    }

    public Optional<Account> find(long userId) {
        if (cache == null) {
            return users.findById(userId).map(UserEntity::toAccount);
        }
        return cache.get(userId, id -> users.findById(id).map(UserEntity::toAccount));
    }

    /** 结算扣费后同步扣减本地缓存中的余额快照，避免异步刷盘窗口内余额判断滞后。 */
    public void deductLocal(long userId, BigDecimal cost) {
        if (cache == null || cost == null || cost.signum() <= 0) return;
        cache.asMap().computeIfPresent(userId, (_, existing) -> existing.map(
                acc -> new Account(acc.userId(), acc.balance().subtract(cost), acc.groupRatio())));
    }

    public void evictLocal(long userId) {
        if (cache != null) cache.invalidate(userId);
    }

    public void evictAllLocal() {
        if (cache != null) cache.invalidateAll();
    }
}
