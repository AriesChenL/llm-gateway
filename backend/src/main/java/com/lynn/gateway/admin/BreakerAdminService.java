package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.BreakerRuleRequest;
import com.lynn.gateway.admin.dto.BreakerRuleView;
import com.lynn.gateway.admin.dto.BreakerSettingsBody;
import com.lynn.gateway.admin.dto.BreakerSettingsView;
import com.lynn.gateway.audit.AdminAuditService;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 后台改熔断配置。每次写库后立即刷新内存里的快照并通知其他实例，熔断器下一次判断就用新配置。 */
@Service
public class BreakerAdminService {
    private final BreakerSettingsRepository settingsRepo;
    private final BreakerRuleRepository rules;
    private final StoredBreakerSettings source;
    private final ClusterBroadcaster broadcaster;
    private final AdminAuditService audit;

    public BreakerAdminService(BreakerSettingsRepository settingsRepo, BreakerRuleRepository rules,
                               StoredBreakerSettings source, ClusterBroadcaster broadcaster) {
        this(settingsRepo, rules, source, broadcaster, AdminAuditService.NOOP);
    }

    @Autowired
    public BreakerAdminService(BreakerSettingsRepository settingsRepo, BreakerRuleRepository rules,
                               StoredBreakerSettings source, ClusterBroadcaster broadcaster,
                               AdminAuditService audit) {
        this.settingsRepo = settingsRepo;
        this.rules = rules;
        this.source = source;
        this.broadcaster = broadcaster;
        this.audit = audit == null ? AdminAuditService.NOOP : audit;
    }

    public BreakerSettingsView settings() {
        return new BreakerSettingsView(BreakerSettingsBody.of(source.current()), source.usingDefaults());
    }

    @Transactional
    public BreakerSettingsView saveSettings(BreakerSettingsBody body) {
        if (body.minimumCalls() > body.windowSize()) {
            throw GatewayException.badRequest("minimumCalls must not exceed windowSize");
        }
        if (body.slowRouting() != null && body.slowRouting().minimumCalls() > body.slowRouting().windowSize()) {
            throw GatewayException.badRequest("slowRouting.minimumCalls must not exceed slowRouting.windowSize");
        }
        BreakerSettingsBody before = BreakerSettingsBody.of(source.current());
        settingsRepo.save(BreakerSettingsEntity.of(body.toSettings()));
        reloadAndBroadcast();
        BreakerSettingsView after = settings();
        audit.record("breaker.save_settings", "breaker", "global",
                "更新全局熔断与软降级策略", before, after.settings());
        return after;
    }

    /** 删掉后台保存的配置，回到 application.yml 里的默认值；自定义规则不受影响。 */
    @Transactional
    public BreakerSettingsView resetSettings() {
        BreakerSettingsBody before = BreakerSettingsBody.of(source.current());
        settingsRepo.deleteById(BreakerSettingsEntity.ID);
        reloadAndBroadcast();
        BreakerSettingsView after = settings();
        audit.record("breaker.reset_settings", "breaker", "global",
                "重置全局熔断策略为部署默认值", before, after.settings());
        return after;
    }

    public List<BreakerRuleView> rules() {
        return source.current().customRules().stream().map(BreakerRuleView::of).toList();
    }

    @Transactional
    public long createRule(BreakerRuleRequest req) {
        BreakerRuleEntity rule = rules.save(new BreakerRuleEntity(req.name().trim(), codes(req), keyword(req),
                Duration.ofSeconds(req.openSeconds()), req.enabled() == null || req.enabled()));
        reloadAndBroadcast();
        audit.record("breaker.create_rule", "breaker", Long.toString(rule.getId()),
                "创建自定义熔断规则「" + req.name().trim() + "」", null, BreakerRuleView.of(rule.toRule()));
        return rule.getId();
    }

    @Transactional
    public void updateRule(long id, BreakerRuleRequest req) {
        BreakerRuleEntity rule = rules.findById(id).orElseThrow(() -> GatewayException.notFound("breaker rule " + id));
        BreakerRuleView before = BreakerRuleView.of(rule.toRule());
        rule.update(req.name().trim(), codes(req), keyword(req), Duration.ofSeconds(req.openSeconds()),
                req.enabled() == null || req.enabled());
        rules.save(rule);
        reloadAndBroadcast();
        audit.record("breaker.update_rule", "breaker", Long.toString(id),
                "更新自定义熔断规则「" + req.name().trim() + "」", before, BreakerRuleView.of(rule.toRule()));
    }

    @Transactional
    public void deleteRule(long id) {
        BreakerRuleEntity rule = rules.findById(id).orElseThrow(() -> GatewayException.notFound("breaker rule " + id));
        BreakerRuleView before = BreakerRuleView.of(rule.toRule());
        rules.deleteById(id);
        reloadAndBroadcast();
        audit.record("breaker.delete_rule", "breaker", Long.toString(id),
                "删除自定义熔断规则「" + before.name() + "」", before, null);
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
