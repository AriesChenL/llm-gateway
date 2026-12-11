package com.lynn.gateway.breaker;

/** 当前生效的熔断配置。实现要保证 {@link #current()} 足够便宜，熔断器每次调用都会读。 */
public interface BreakerSettingsSource {

    BreakerSettings current();
}
