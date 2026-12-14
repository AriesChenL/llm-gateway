package com.lynn.gateway.cluster;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 基于 Redis Pub/Sub 的集群事件广播器。
 * 每条消息携带发送方 {@code instanceId}，接收端会跳过自身发出的回环消息。
 */
public class RedisClusterBroadcaster implements ClusterBroadcaster {
    private static final Logger log = LoggerFactory.getLogger(RedisClusterBroadcaster.class);

    private final StringRedisTemplate redis;
    private final String channel;
    private final String instanceId = UUID.randomUUID().toString();

    public RedisClusterBroadcaster(StringRedisTemplate redis, RedisProperties props) {
        this.redis = redis;
        this.channel = props.key("events");
    }

    public String instanceId() {
        return instanceId;
    }

    public String channel() {
        return channel;
    }

    @Override
    public void publish(ClusterEvent event) {
        try {
            redis.convertAndSend(channel, instanceId + "|" + event.name());
        } catch (DataAccessException e) {
            // 即使 Pub/Sub 暂时不可用，各实例仍有 30s 缓存 TTL / 定时重载兜底
            log.warn("failed to publish cluster event {} to redis: {}", event, e.getMessage());
        }
    }
}
