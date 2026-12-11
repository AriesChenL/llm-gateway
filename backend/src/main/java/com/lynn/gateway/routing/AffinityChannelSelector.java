package com.lynn.gateway.routing;

import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.domain.Channel;
import java.nio.ByteBuffer;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 先按优先级从高到低，同优先级内按亲和键做加权 rendezvous 哈希：同一个会话总是优先同一个渠道
 * （上游 prompt cache 才能命中），不同会话按权重分散；停用一个渠道时只有原本落在它上面的会话会迁移。
 */
@Component
public class AffinityChannelSelector implements ChannelSelector {

    @Override
    public List<Channel> order(List<Channel> candidates, String affinityKey) {
        long seed = ByteBuffer.wrap(Hashing.sha256(affinityKey)).getLong();
        return candidates.stream()
                .sorted(Comparator.comparingInt(Channel::priority).reversed()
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
