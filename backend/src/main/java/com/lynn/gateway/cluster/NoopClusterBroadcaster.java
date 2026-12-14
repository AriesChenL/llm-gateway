package com.lynn.gateway.cluster;

import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/** 单机内存模式下的默认广播器（不执行任何网络调用）。 */
@Component
@Conditional(RedisEnabledCondition.Disabled.class)
public class NoopClusterBroadcaster implements ClusterBroadcaster {
    @Override
    public void publish(ClusterEvent event) {
        // 单机模式无需广播
    }
}
