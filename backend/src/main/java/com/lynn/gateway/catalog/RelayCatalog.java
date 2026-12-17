package com.lynn.gateway.catalog;

import com.lynn.gateway.cluster.ClusterBroadcaster;
import com.lynn.gateway.cluster.ClusterEvent;
import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.entity.ApiKeyEntity;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.entity.ModelEntity;
import com.lynn.gateway.repository.ApiKeyRepository;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelRepository;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 转发链路每个请求都要读的数据（API Key、渠道、模型价格、模型名解析），带本地缓存。
 *
 * <p>后台修改这些数据时发布 {@link CatalogChangedEvent}，这里在事务提交后清掉对应缓存，修改立即生效。
 * 启用 Redis 时同时通过 {@link ClusterBroadcaster} 通知其他副本立即失效本地缓存，无需等待 30 秒 TTL。
 * 不能在修改方法上直接用 {@code @CacheEvict}：它会在事务提交前清缓存，并发请求可能把旧数据重新读进缓存。
 * 用户余额每个请求都在变，不缓存。
 */
@Service
@EnableCaching
public class RelayCatalog {
    static final String API_KEYS = "apiKeys";
    static final String CHANNELS = "channels";
    static final String PRICES = "prices";
    static final String MODEL_RESOLUTION = "modelResolution";
    static final String MODEL_NAMES = "modelNames";
    static final String MODEL_FALLBACKS = "modelFallbacks";
    static final String MODEL_FALLBACK_POLICIES = "modelFallbackPolicies";
    private static final int MAX_FALLBACK_CHAIN = 8;

    private final ApiKeyRepository keys;
    private final ChannelRepository channels;
    private final ModelRepository models;
    private final CacheManager caches;
    private final ClusterBroadcaster broadcaster;

    public RelayCatalog(ApiKeyRepository keys, ChannelRepository channels, ModelRepository models,
                        CacheManager caches, ClusterBroadcaster broadcaster) {
        this.keys = keys;
        this.channels = channels;
        this.models = models;
        this.caches = caches;
        this.broadcaster = broadcaster;
    }

    /** 按 Key 的哈希查找启用中的 API Key；查不到的结果也会缓存，避免无效 Key 反复打数据库。 */
    @Cacheable(API_KEYS)
    public Optional<ApiKey> apiKey(String keyHash) {
        return keys.findByKeyHashAndEnabledTrue(keyHash).map(ApiKeyEntity::toApiKey);
    }

    /** 支持某模型的已启用渠道（不限上游协议，跨协议由网关统一 IR 适配，上游 Key 已解密）。 */
    @Cacheable(CHANNELS)
    public List<Channel> servingChannels(String model) {
        return channels.findServingByModel(model).stream().map(ChannelEntity::toChannel).toList();
    }

    /** 未定价或不在目录里时为 empty。 */
    @Cacheable(PRICES)
    public Optional<ModelPrice> price(String model) {
        return models.findById(model).map(ModelEntity::toPrice);
    }

    /** 调用方发来的名字对应哪个统一对外模型：本身就是目录里的名字，或者是某个模型的别名；都不是时为 empty。 */
    @Cacheable(MODEL_RESOLUTION)
    public Optional<String> resolveModel(String requested) {
        return models.existsById(requested) ? Optional.of(requested) : models.findModelByAlias(requested);
    }

    @Cacheable(MODEL_NAMES)
    public List<String> enabledModelNames() {
        return channels.findEnabledModelNames();
    }

    /**
     * 展开完整的有序候选模型链（含主模型自身，按广度优先去重展开并限制上限，避免环路）。
     * 直接缓存展开结果，避免同类内自调用绕过 {@code @Cacheable} 代理。
     */
    @Cacheable(MODEL_FALLBACKS)
    public List<String> resolveFallbackChain(String primaryModel) {
        if (primaryModel == null || primaryModel.isBlank()) return List.of();
        Set<String> chain = new LinkedHashSet<>();
        chain.add(primaryModel);
        List<String> queue = new ArrayList<>();
        queue.add(primaryModel);
        for (int i = 0; i < queue.size() && chain.size() < MAX_FALLBACK_CHAIN; i++) {
            String cur = queue.get(i);
            List<String> nexts = models.findById(cur).map(ModelEntity::getFallbackModels).orElse(List.of());
            for (String next : nexts) {
                if (next == null || next.isBlank()) continue;
                if (chain.add(next)) {
                    queue.add(next);
                    if (chain.size() >= MAX_FALLBACK_CHAIN) break;
                }
            }
        }
        return List.copyOf(chain);
    }

    /** 查询模型已配置的自定义降级路径策略（未配置时为 empty）。 */
    @Cacheable(MODEL_FALLBACK_POLICIES)
    public Optional<FallbackPolicy> fallbackPolicy(String model) {
        if (model == null || model.isBlank()) return Optional.empty();
        return models.findById(model).map(ModelEntity::getFallbackPolicy);
    }

    /** 没有事务时（fallbackExecution）也照样清，保证修改一定生效，并向集群其他副本广播失效。 */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onChanged(CatalogChangedEvent event) {
        evictLocal(event.part());
        broadcaster.publish(ClusterEvent.forCatalog(event.part()));
    }

    /** 仅清理本实例的 Caffeine 缓存（供跨实例广播监听回调使用，避免循环广播）。 */
    public void evictLocal(CatalogChangedEvent.Part part) {
        switch (part) {
            case API_KEYS -> clear(API_KEYS);
            case CHANNELS -> {
                clear(CHANNELS);
                clear(MODEL_NAMES);
            }
            case MODELS -> {
                clear(PRICES);
                clear(MODEL_RESOLUTION);
                clear(MODEL_NAMES);
                clear(MODEL_FALLBACKS);
                clear(MODEL_FALLBACK_POLICIES);
            }
        }
    }

    private void clear(String name) {
        var cache = caches.getCache(name);
        if (cache != null) cache.clear();
    }
}
