package com.lynn.gateway.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.mock.env.MockEnvironment;

class RedisConditionTest {
    private final RedisEnabledCondition enabled = new RedisEnabledCondition();
    private final RedisEnabledCondition.Disabled disabled = new RedisEnabledCondition.Disabled();

    private boolean isEnabled(MockEnvironment env) {
        ConditionContext ctx = mock(ConditionContext.class);
        when(ctx.getEnvironment()).thenReturn(env);
        return enabled.matches(ctx, mock(AnnotatedTypeMetadata.class));
    }

    private boolean isDisabled(MockEnvironment env) {
        ConditionContext ctx = mock(ConditionContext.class);
        when(ctx.getEnvironment()).thenReturn(env);
        return disabled.matches(ctx, mock(AnnotatedTypeMetadata.class));
    }

    @Test
    void disabledByDefaultWhenUrlIsBlank() {
        MockEnvironment env = new MockEnvironment().withProperty("gateway.redis.url", "");
        assertThat(isEnabled(env)).isFalse();
        assertThat(isDisabled(env)).isTrue();
    }

    @Test
    void autoEnabledWhenUrlIsProvided() {
        MockEnvironment env = new MockEnvironment().withProperty("gateway.redis.url", "redis://localhost:6379");
        assertThat(isEnabled(env)).isTrue();
        assertThat(isDisabled(env)).isFalse();
    }

    @Test
    void explicitFalseOverridesNonBlankUrl() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("gateway.redis.enabled", "false")
                .withProperty("gateway.redis.url", "redis://localhost:6379");
        assertThat(isEnabled(env)).isFalse();
        assertThat(isDisabled(env)).isTrue();
    }

    @Test
    void explicitTrueEnablesEvenWithoutUrl() {
        MockEnvironment env = new MockEnvironment().withProperty("gateway.redis.enabled", "true");
        assertThat(isEnabled(env)).isTrue();
        assertThat(isDisabled(env)).isFalse();
    }
}
