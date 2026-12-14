package com.lynn.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.ApiKey;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class KeyRateLimiterTest {
    private final KeyRateLimiter limiter = new KeyRateLimiter();

    @Test
    void allowsUpToTheLimitThenTellsHowLongToWait() {
        ApiKey key = new ApiKey(1, 1, 2);
        assertThat(limiter.tryAcquire(key)).isEmpty();
        assertThat(limiter.tryAcquire(key)).isEmpty();
        assertThat(limiter.tryAcquire(key)).get()
                .satisfies(wait -> assertThat(wait).isPositive().isLessThanOrEqualTo(Duration.ofMinutes(1)));
    }

    @Test
    void noLimitMeansUnlimited() {
        ApiKey key = new ApiKey(1, 1, null);
        for (int i = 0; i < 1000; i++) assertThat(limiter.tryAcquire(key)).isEmpty();
    }

    @Test
    void changedLimitAppliesImmediately() {
        assertThat(limiter.tryAcquire(new ApiKey(1, 1, 1))).isEmpty();
        assertThat(limiter.tryAcquire(new ApiKey(1, 1, 1))).isPresent();
        // 管理员把上限调到 3：不用等下一分钟
        assertThat(limiter.tryAcquire(new ApiKey(1, 1, 3))).isEmpty();
    }

    @Test
    void keysAreLimitedIndependently() {
        assertThat(limiter.tryAcquire(new ApiKey(1, 1, 1))).isEmpty();
        assertThat(limiter.tryAcquire(new ApiKey(1, 1, 1))).isPresent();
        assertThat(limiter.tryAcquire(new ApiKey(2, 1, 1))).isEmpty();
    }

    @Test
    void tpmLimitBlocksAfterTokensExceededAndResetsWhenRaised() {
        ApiKey key = new ApiKey(10, 1, null, 1000, null, null, null, java.util.List.of(), null);
        assertThat(limiter.checkTpm(key)).isEmpty();
        limiter.recordTokens(key, 600);
        assertThat(limiter.checkTpm(key)).isEmpty();
        limiter.recordTokens(key, 500);
        assertThat(limiter.checkTpm(key)).isPresent();
        // 调高 TPM 上限后立即生效
        ApiKey raised = new ApiKey(10, 1, null, 5000, null, null, null, java.util.List.of(), null);
        assertThat(limiter.checkTpm(raised)).isEmpty();
    }
}
