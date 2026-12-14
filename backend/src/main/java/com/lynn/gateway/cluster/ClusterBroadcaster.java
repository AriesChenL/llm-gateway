package com.lynn.gateway.cluster;

/**
 * 向集群内其他实例广播配置或目录变更事件，令各实例立即失效本地缓存或重载配置。
 * 单机模式下为无操作实现，启用 Redis 时通过 Pub/Sub 推送。
 */
public interface ClusterBroadcaster {
    void publish(ClusterEvent event);
}
