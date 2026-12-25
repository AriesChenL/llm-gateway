package com.lynn.gateway.breaker;

import java.time.Duration;
import java.util.Optional;

/**
 * 一次渠道调用占用的熔断名额。用 try-with-resources 持有：没有记录过结果就关闭时自动归还，
 * 任何异常出口都不会漏还半开名额。只在处理该请求的线程里使用。
 */
public final class ChannelPermit implements AutoCloseable {
    private final ChannelHealth health;
    private final long channelId;
    private final boolean probe;
    private boolean settled;

    ChannelPermit(ChannelHealth health, long channelId, boolean probe) {
        this.health = health;
        this.channelId = channelId;
        this.probe = probe;
    }

    /** 降级步骤设置了忽略熔断：照常调用，但不占名额也不计入统计。 */
    public static ChannelPermit untracked() {
        return new ChannelPermit(null, 0, false);
    }

    public Optional<Trip> record(CallOutcome outcome) {
        // 试探已按「开始正常出内容」提前结算过，之后只需要补记故障
        if (health == null || (settled && !outcome.channelFault())) return Optional.empty();
        settled = true;
        return health.record(outcome, probe);
    }

    /** 上游已开始正常返回内容：半开试探就此算成功，不用等几分钟的长回答结束才放开其他请求。 */
    public void contentStarted(int status, Duration elapsed) {
        if (probe && !settled) record(CallOutcome.response(channelId, status, null, null, elapsed));
    }

    @Override
    public void close() {
        if (health == null || settled) return;
        settled = true;
        health.release(channelId);
    }
}
