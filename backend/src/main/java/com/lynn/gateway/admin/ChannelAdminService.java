package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ChannelRequest;
import com.lynn.gateway.audit.AdminAuditService;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.ChannelHealthStatus;
import com.lynn.gateway.catalog.CatalogChangedEvent;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.ChannelSummary;
import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.entity.ModelEntity;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.protocol.ProtocolRegistry;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelRepository;
import com.lynn.gateway.upstream.ProxyConfig;
import com.lynn.gateway.upstream.UpstreamOrigin;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ChannelAdminService {
    private final ChannelRepository channels;
    private final ModelRepository models;
    private final ChannelHealth health;
    private final ApplicationEventPublisher events;
    private final ProtocolRegistry protocols;
    private final AdminAuditService audit;

    public ChannelAdminService(ChannelRepository channels, ModelRepository models, ChannelHealth health,
                               ApplicationEventPublisher events, ProtocolRegistry protocols) {
        this(channels, models, health, events, protocols, AdminAuditService.NOOP);
    }

    @Autowired
    public ChannelAdminService(ChannelRepository channels, ModelRepository models, ChannelHealth health,
                               ApplicationEventPublisher events, ProtocolRegistry protocols,
                               AdminAuditService audit) {
        this.channels = channels;
        this.models = models;
        this.health = health;
        this.events = events;
        this.protocols = protocols;
        this.audit = audit == null ? AdminAuditService.NOOP : audit;
    }

    @Transactional(readOnly = true)
    public List<ChannelSummary> list() {
        return channels.findAllByOrderByPriorityDescIdAsc().stream().map(ChannelEntity::toSummary).toList();
    }

    @Transactional
    public long create(ChannelRequest req) {
        if (isBlank(req.apiKey())) throw GatewayException.badRequest("apiKey is required");
        ChannelEntity channel = new ChannelEntity(req.apiKey());
        String proxyUrl = ProxyConfig.normalize(req.proxyUrl());
        configure(channel, req, proxyUrl);
        ChannelEntity saved = channels.save(channel);
        long id = saved.getId();
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.CHANNELS));
        audit.record("channel.create", "channel", Long.toString(id),
                "创建渠道「" + saved.getName() + "」（" + saved.toSummary().protocol() + "）",
                null, saved.toSummary());
        return id;
    }

    /** apiKey 留空就保留原来的，管理员永远不需要看到它；proxyUrl 传原脱敏值保留密码、传空清空为直连。改过配置的渠道从正常状态重新开始统计。 */
    @Transactional
    public void update(long id, ChannelRequest req) {
        ChannelEntity channel = channels.findById(id)
                .orElseThrow(() -> GatewayException.notFound("channel " + id + " not found"));
        ChannelSummary before = channel.toSummary();
        String proxyUrl = ProxyConfig.resolveForUpdate(req.proxyUrl(), channel.getProxyUrl());
        if (isBlank(req.apiKey())) UpstreamOrigin.requireSameForStoredKey(before.baseUrl(), req.baseUrl());
        Map<String, String> nextDeployments = deployments(req.deployments());
        checkPinnedChannelDeployments(id, channel.getName(), nextDeployments);
        configureWithDeployments(channel, req, proxyUrl, nextDeployments);
        if (!isBlank(req.apiKey())) channel.replaceKey(req.apiKey());
        health.reset(id);
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.CHANNELS));
        audit.record("channel.update", "channel", Long.toString(id),
                "更新渠道「" + channel.getName() + "」配置",
                before, channel.toSummary());
    }

    @Transactional
    public void delete(long id) {
        List<String> referrers = models.findAllByOrderByNameAsc().stream()
                .filter(m -> m.getFallbackPolicy() != null
                        && m.getFallbackPolicy().resolvedSteps().stream()
                                .anyMatch(s -> Long.valueOf(id).equals(s.channelId())))
                .map(ModelEntity::getName)
                .toList();
        if (!referrers.isEmpty()) {
            throw new GatewayException(409, "conflict",
                    "channel #" + id + " is still referenced in custom fallback policies of " + referrers);
        }
        ChannelSummary before = channels.findById(id).map(ChannelEntity::toSummary).orElse(null);
        channels.deleteById(id);
        health.forget(id);
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.CHANNELS));
        audit.record("channel.delete", "channel", Long.toString(id),
                "删除渠道" + (before != null ? "「" + before.name() + "」" : " #" + id),
                before, null);
    }

    @Transactional(readOnly = true)
    public List<ChannelHealthStatus> health() {
        return channels.findAll().stream().map(c -> health.status(c.getId())).toList();
    }

    /** 管理员确认渠道已经修好后手动恢复，不用等熔断到期。 */
    @Transactional
    public void resetBreaker(long id) {
        ChannelEntity channel = channels.findById(id)
                .orElseThrow(() -> GatewayException.notFound("channel " + id + " not found"));
        ChannelHealthStatus before = health.status(id);
        health.reset(id);
        audit.record("channel.reset_breaker", "channel", Long.toString(id),
                "手动恢复渠道「" + channel.getName() + "」健康状态",
                before, health.status(id));
    }

    private void configure(ChannelEntity channel, ChannelRequest req, String proxyUrl) {
        configureWithDeployments(channel, req, proxyUrl, deployments(req.deployments()));
    }

    private void configureWithDeployments(ChannelEntity channel, ChannelRequest req, String proxyUrl,
                                          Map<String, String> deployments) {
        ProtocolAdapter adapter = protocols.require(req.protocol());
        channel.configure(req.name().trim(), adapter.id(), req.baseUrl().trim().replaceAll("/+$", ""),
                proxyUrl,
                deployments,
                req.priority() == null ? 0 : req.priority(),
                req.weight() == null ? 1 : req.weight(),
                req.priceMultiplier() == null ? BigDecimal.ONE : req.priceMultiplier(),
                req.enabled() == null || req.enabled());
    }

    /** 更新渠道部署时，若移除了仍被某模型自定义降级路径精确绑定的模型部署，拒绝保存避免静默失效。 */
    private void checkPinnedChannelDeployments(long channelId, String channelName, Map<String, String> nextDeployments) {
        for (ModelEntity m : models.findAllByOrderByNameAsc()) {
            FallbackPolicy policy = m.getFallbackPolicy();
            if (policy == null) continue;
            for (FallbackPolicy.Step step : policy.resolvedSteps()) {
                if (Long.valueOf(channelId).equals(step.channelId())
                        && !nextDeployments.containsKey(step.model())) {
                    throw new GatewayException(409, "conflict",
                            "渠道「" + channelName + "」上的模型 " + step.model()
                                    + " 仍被模型「" + m.getName() + "」的自定义降级路径引用，请先调整降级路径");
                }
            }
        }
    }

    /** 渠道只能提供目录里有的对外模型，同一个模型只能出现一次；上游名留空就用对外名。 */
    private Map<String, String> deployments(List<ChannelRequest.Deployment> requested) {
        Map<String, String> result = new LinkedHashMap<>();
        for (ChannelRequest.Deployment d : requested) {
            String model = d.model().trim();
            if (!models.existsById(model)) {
                throw GatewayException.badRequest("model " + model + " is not in the model catalog, add it on the models page first");
            }
            if (result.containsKey(model)) throw GatewayException.badRequest("model " + model + " is listed twice");
            result.put(model, isBlank(d.upstreamModel()) ? model : d.upstreamModel().trim());
        }
        return result;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
