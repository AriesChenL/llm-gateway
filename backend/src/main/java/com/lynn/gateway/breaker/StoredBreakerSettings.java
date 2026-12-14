package com.lynn.gateway.breaker;

import com.lynn.gateway.entity.BreakerRuleEntity;
import com.lynn.gateway.entity.BreakerSettingsEntity;
import com.lynn.gateway.repository.BreakerRuleRepository;
import com.lynn.gateway.repository.BreakerSettingsRepository;
import java.util.List;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 从数据库读熔断配置，在内存里保留一份快照供熔断器随时读取。后台保存后调用 {@link #reload()} 立即生效；
 * 每 30 秒再从库里重读一次，多实例部署时其他实例也能跟上。
 */
@Service
public class StoredBreakerSettings implements BreakerSettingsSource {
    private final BreakerSettingsRepository settingsRepo;
    private final BreakerRuleRepository rules;
    private final BreakerProperties defaults;
    private volatile BreakerSettings current;

    public StoredBreakerSettings(BreakerSettingsRepository settingsRepo, BreakerRuleRepository rules,
                                 BreakerProperties defaults) {
        this.settingsRepo = settingsRepo;
        this.rules = rules;
        this.defaults = defaults;
        reload();
    }

    @Override
    public BreakerSettings current() {
        return current;
    }

    /** 后台还没保存过时为 true，此时用的是 application.yml 里的默认值。 */
    public boolean usingDefaults() {
        return !settingsRepo.existsById(BreakerSettingsEntity.ID);
    }

    @Scheduled(fixedDelayString = "30s", initialDelayString = "30s")
    public void reload() {
        List<BreakerSettings.CustomRule> custom = rules.findAllByOrderByIdAsc().stream().map(BreakerRuleEntity::toRule).toList();
        current = settingsRepo.findById(BreakerSettingsEntity.ID)
                .map(e -> e.toSettings(custom))
                .orElseGet(() -> withRules(defaults.defaults(), custom));
    }

    private static BreakerSettings withRules(BreakerSettings s, List<BreakerSettings.CustomRule> custom) {
        return new BreakerSettings(s.errorRate(), s.authFailure(), s.quotaExhausted(), s.retryAfter(), custom, s.slowRouting());
    }
}
