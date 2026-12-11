package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ChannelRequest;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.ChannelHealthStatus;
import com.lynn.gateway.catalog.CatalogChangedEvent;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.ChannelSummary;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.repository.ChannelRepository;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ChannelAdminService {
    private final ChannelRepository channels;
    private final ChannelHealth health;
    private final ApplicationEventPublisher events;
    /** 有对应适配器 bean 的协议都可以用；新增协议时这里不用改。 */
    private final Set<String> protocols;

    public ChannelAdminService(ChannelRepository channels, ChannelHealth health, ApplicationEventPublisher events,
                               List<ProtocolAdapter> adapters) {
        this.channels = channels;
        this.health = health;
        this.events = events;
        this.protocols = adapters.stream().map(ProtocolAdapter::id).collect(Collectors.toCollection(TreeSet::new));
    }

    @Transactional(readOnly = true)
    public List<ChannelSummary> list() {
        return channels.findAllByOrderByPriorityDescIdAsc().stream().map(ChannelEntity::toSummary).toList();
    }

    @Transactional
    public long create(ChannelRequest req) {
        if (isBlank(req.apiKey())) throw GatewayException.badRequest("apiKey is required");
        ChannelEntity channel = new ChannelEntity(req.apiKey());
        configure(channel, req);
        long id = channels.save(channel).getId();
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.CHANNELS));
        return id;
    }

    /** apiKey 留空就保留原来的，管理员永远不需要看到它。改过配置的渠道从正常状态重新开始统计。 */
    @Transactional
    public void update(long id, ChannelRequest req) {
        ChannelEntity channel = channels.findById(id)
                .orElseThrow(() -> GatewayException.notFound("channel " + id + " not found"));
        configure(channel, req);
        if (!isBlank(req.apiKey())) channel.replaceKey(req.apiKey());
        health.reset(id);
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.CHANNELS));
    }

    @Transactional
    public void delete(long id) {
        channels.deleteById(id);
        health.forget(id);
        events.publishEvent(new CatalogChangedEvent(CatalogChangedEvent.Part.CHANNELS));
    }

    @Transactional(readOnly = true)
    public List<ChannelHealthStatus> health() {
        return channels.findAll().stream().map(c -> health.status(c.getId())).toList();
    }

    /** 管理员确认渠道已经修好后手动恢复，不用等熔断到期。 */
    public void resetBreaker(long id) {
        if (!channels.existsById(id)) throw GatewayException.notFound("channel " + id + " not found");
        health.reset(id);
    }

    private void configure(ChannelEntity channel, ChannelRequest req) {
        if (!protocols.contains(req.protocol())) {
            throw GatewayException.badRequest("protocol must be one of " + protocols);
        }
        channel.configure(req.name().trim(), req.protocol(), req.baseUrl().replaceAll("/+$", ""),
                req.models().stream().map(String::trim).toList(),
                req.modelMap() == null ? Map.of() : req.modelMap(),
                req.priority() == null ? 0 : req.priority(),
                req.weight() == null ? 1 : req.weight(),
                req.enabled() == null || req.enabled());
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
