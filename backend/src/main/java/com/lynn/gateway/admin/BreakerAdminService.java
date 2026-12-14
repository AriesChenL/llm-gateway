package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.BreakerRuleRequest;
import com.lynn.gateway.admin.dto.BreakerRuleView;
import com.lynn.gateway.admin.dto.BreakerSettingsBody;
import com.lynn.gateway.admin.dto.BreakerSettingsView;
import com.lynn.gateway.breaker.StoredBreakerSettings;
import com.lynn.gateway.cluster.ClusterBroadcaster;
import com.lynn.gateway.cluster.ClusterEvent;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.entity.BreakerRuleEntity;
import com.lynn.gateway.entity.BreakerSettingsEntity;
import com.lynn.gateway.repository.BreakerRuleRepository;
import com.lynn.gateway.repository.BreakerSettingsRepository;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.stereotype.Service;

/** 后台改熔断配置。每次写库后立即刷新内存里的快照并通知其他实例，熔断器下一次判断就用新配置。 */
@Service
public class BreakerAdminService {
    private final BreakerSettingsRepository settingsRepo;
    private final BreakerRuleRepository rules;
    private final StoredBreakerSettings source;
    private final ClusterBroadcaster broadcaster;

    public BreakerAdminService(BreakerSettingsRepository settingsRepo, BreakerRuleRepository rules,
                               StoredBreakerSettings source, ClusterBroadcaster broadcaster) {
        this.settingsRepo = settingsRepo;
        this.rules = rules;
        this.source = source;
        this.broadcaster = broadcaster;
    }

    public BreakerSettingsView settings() {
        return new BreakerSettingsView(BreakerSettingsBody.of(source.current()), source.usingDefaults());
    }

    public BreakerSettingsView saveSettings(BreakerSettingsBody body) {
        if (body.minimumCalls() > body.windowSize()) {
            throw GatewayException.badRequest("minimumCalls must not exceed windowSize");
        }
        if (body.slowRouting() != null && body.slowRouting().minimumCalls() > body.slowRouting().windowSize()) {
            throw GatewayException.badRequest("slowRouting.minimumCalls must not exceed slowRouting.windowSize");
        }
        settingsRepo.save(BreakerSettingsEntity.of(body.toSettings()));
        reloadAndBroadcast();
        return settings();
    }

    /** 删掉后台保存的配置，回到 application.yml 里的默认值；自定义规则不受影响。 */
    public BreakerSettingsView resetSettings() {
        settingsRepo.deleteById(BreakerSettingsEntity.ID);
        reloadAndBroadcast();
        return settings();
    }

    public List<BreakerRuleView> rules() {
        return source.current().customRules().stream().map(BreakerRuleView::of).toList();
    }

    public long createRule(BreakerRuleRequest req) {
        BreakerRuleEntity rule = rules.save(new BreakerRuleEntity(req.name().trim(), codes(req), keyword(req),
                Duration.ofSeconds(req.openSeconds()), req.enabled() == null || req.enabled()));
        reloadAndBroadcast();
        return rule.getId();
    }

    public void updateRule(long id, BreakerRuleRequest req) {
        BreakerRuleEntity rule = rules.findById(id).orElseThrow(() -> GatewayException.notFound("breaker rule " + id));
        rule.update(req.name().trim(), codes(req), keyword(req), Duration.ofSeconds(req.openSeconds()),
                req.enabled() == null || req.enabled());
        rules.save(rule);
        reloadAndBroadcast();
    }

    public void deleteRule(long id) {
        if (!rules.existsById(id)) throw GatewayException.notFound("breaker rule " + id);
        rules.deleteById(id);
        reloadAndBroadcast();
    }

    private void reloadAndBroadcast() {
        source.reload();
        broadcaster.publish(ClusterEvent.BREAKER_SETTINGS);
    }

    private static Set<Integer> codes(BreakerRuleRequest req) {
        Set<Integer> codes = new TreeSet<>(req.statusCodes() == null ? List.of() : req.statusCodes());
        if (codes.isEmpty() && keyword(req) == null) {
            throw GatewayException.badRequest("give at least one status code or a keyword");
        }
        return codes;
    }

    private static String keyword(BreakerRuleRequest req) {
        return req.keyword() == null || req.keyword().isBlank() ? null : req.keyword().trim();
    }
}
