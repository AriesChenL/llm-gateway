package com.lynn.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.Channel;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class AffinityChannelSelectorTest {
    private final AffinityChannelSelector selector = new AffinityChannelSelector();

    private static Channel channel(long id, int priority, int weight) {
        return new Channel(id, "c" + id, "openai", "http://x", "k", Map.of(), priority, weight);
    }

    @Test
    void sameKeyAlwaysGetsSameOrder() {
        List<Channel> candidates = List.of(channel(1, 0, 1), channel(2, 0, 1), channel(3, 0, 1));
        List<Channel> first = selector.order(candidates, "conv-a");
        for (int i = 0; i < 20; i++) {
            // 候选列表顺序变了，结果也不能变
            assertThat(selector.order(candidates.reversed(), "conv-a")).isEqualTo(first);
        }
    }

    @Test
    void higherPriorityAlwaysFirst() {
        Channel low = channel(1, 0, 100);
        Channel high = channel(2, 10, 1);
        IntStream.range(0, 50).forEach(i ->
                assertThat(selector.order(List.of(low, high), "k" + i).getFirst()).isEqualTo(high));
    }

    @Test
    void weightsSpreadConversationsProportionally() {
        Channel heavy = channel(1, 0, 3);
        Channel light = channel(2, 0, 1);
        long onHeavy = IntStream.range(0, 4000)
                .filter(i -> selector.order(List.of(heavy, light), "conv-" + i).getFirst() == heavy)
                .count();
        // 权重 3:1，期望约 75%
        assertThat(onHeavy / 4000.0).isBetween(0.72, 0.78);
    }

    @Test
    void removingAChannelOnlyMovesItsOwnConversations() {
        Channel a = channel(1, 0, 1);
        Channel b = channel(2, 0, 1);
        Channel c = channel(3, 0, 1);
        for (int i = 0; i < 500; i++) {
            String key = "conv-" + i;
            Channel before = selector.order(List.of(a, b, c), key).getFirst();
            Channel after = selector.order(List.of(a, b), key).getFirst();
            // 原来不在 c 上的会话，去掉 c 之后必须留在原渠道，缓存才不会失效
            if (before != c) assertThat(after).isEqualTo(before);
        }
    }
}
