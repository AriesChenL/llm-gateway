package com.lynn.gateway.routing;

import com.lynn.gateway.breaker.ChannelLatencyTracker;
import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.domain.Channel;
import java.nio.ByteBuffer;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 软降级感知 + 优先级 + 加权会话亲和路由：
 * <ol>
 *   <li>先将响应正常的健康渠道排在因 TTFT 偏慢被自动降权的渠道之前（无健康备选时降权渠道仍可兜底）；</li>
 *   <li>同健康分层内按优先级从高到低；</li>
 *   <li>同优先级内按亲和键做加权 rendezvous 哈希，保证同会话稳定命中同一渠道以最大化 Prompt Cache 命中。</li>
 * </ol>
 */
@Component
public class AffinityChannelSelector implements ChannelSelector {
    private final ChannelLatencyTracker latencyTracker;

    /** 供单测直接构造（不启用延迟降权）。 */
    public AffinityChannelSelector() {
        this(null);
    }

    @Autowired
    public AffinityChannelSelector(ChannelLatencyTracker latencyTracker) {
        this.latencyTracker = latencyTracker;
    }

    @Override
    public List<Channel> order(List<Channel> candidates, String affinityKey) {
        long seed = ByteBuffer.wrap(Hashing.sha256(affinityKey)).getLong();
        // 先取好再排序：比较器会被反复调用，Redis 模式下每次都是一次网络往返
        Set<Long> degraded = latencyTracker == null || candidates.size() < 2 ? Set.of()
                : candidates.stream().map(Channel::id).filter(latencyTracker::isDegraded).collect(Collectors.toSet());
        return candidates.stream()
                .sorted(Comparator.comparing((Channel c) -> degraded.contains(c.id()))
                        .thenComparing(Comparator.comparingInt(Channel::priority).reversed())
                        .thenComparing(Comparator.comparingDouble((Channel c) -> score(seed, c)).reversed()))
                .toList();
    }

    static double score(long seed, Channel c) {
        long h = mix(seed ^ (c.id() * 0x9E3779B97F4A7C15L));
        double u = ((h >>> 11) + 0.5) / 0x1p53; // 均匀分布在 (0, 1) 之间
        return -c.weight() / Math.log(u);
    }

    /** SplitMix64 的混淆函数，把输入打散成均匀分布的 64 位值。 */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
