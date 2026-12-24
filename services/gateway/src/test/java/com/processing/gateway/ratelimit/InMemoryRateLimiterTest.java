package com.processing.gateway.ratelimit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryRateLimiterTest {

    private static final String CLIENT = "POST /api/transactions:192.0.2.1";
    private static final String OTHER_CLIENT = "POST /api/transactions:192.0.2.2";
    private static final Duration BUCKET_TTL = Duration.ofMinutes(10);
    private static final long MAX_BUCKETS = 100;

    private final AtomicLong elapsedNanos = new AtomicLong();

    @Test
    void shouldAllowWhenRequestConsumesLastAvailableToken() {
        // Arrange
        InMemoryRateLimiter limiter = limiter(2, 1);
        limiter.allowRequest(CLIENT);

        // Act
        boolean allowed = limiter.allowRequest(CLIENT);

        // Assert
        assertThat(allowed).isTrue();
    }

    @Test
    void shouldRejectWhenBucketCapacityIsExhausted() {
        // Arrange
        InMemoryRateLimiter limiter = limiter(2, 1);
        limiter.allowRequest(CLIENT);
        limiter.allowRequest(CLIENT);

        // Act
        boolean allowed = limiter.allowRequest(CLIENT);

        // Assert
        assertThat(allowed).isFalse();
    }

    @ParameterizedTest(name = "capacity={0}")
    @ValueSource(ints = {0, -1})
    void shouldRejectWhenCapacityIsNotPositive(int capacity) {
        // Arrange
        InMemoryRateLimiter limiter = limiter(capacity, 1);

        // Act
        boolean allowed = limiter.allowRequest(CLIENT);

        // Assert
        assertThat(allowed).isFalse();
    }

    @ParameterizedTest(name = "elapsed nanos={0}, allowed={1}")
    @CsvSource({"499999999, false", "500000000, true", "500000001, true"})
    void shouldEnforceRefillBoundaryWhenBucketIsExhausted(long nanos, boolean expectedAllowed) {
        // Arrange
        InMemoryRateLimiter limiter = limiter(1, 2);
        limiter.allowRequest(CLIENT);
        elapsedNanos.set(nanos);

        // Act
        boolean allowed = limiter.allowRequest(CLIENT);

        // Assert
        assertThat(allowed).isEqualTo(expectedAllowed);
    }

    @Test
    void shouldCapRefilledTokensWhenElapsedTimeExceedsCapacity() {
        // Arrange
        InMemoryRateLimiter limiter = limiter(2, 1);
        limiter.allowRequest(CLIENT);
        limiter.allowRequest(CLIENT);
        elapsedNanos.set(Duration.ofSeconds(3).toNanos());
        limiter.allowRequest(CLIENT);
        limiter.allowRequest(CLIENT);

        // Act
        boolean allowed = limiter.allowRequest(CLIENT);

        // Assert
        assertThat(allowed).isFalse();
    }

    @ParameterizedTest(name = "refill per second={0}")
    @ValueSource(doubles = {0, -1})
    void shouldRejectWhenRefillRateDoesNotAddTokens(double refillRate) {
        // Arrange
        InMemoryRateLimiter limiter = limiter(1, refillRate);
        limiter.allowRequest(CLIENT);
        elapsedNanos.set(Duration.ofSeconds(10).toNanos());

        // Act
        boolean allowed = limiter.allowRequest(CLIENT);

        // Assert
        assertThat(allowed).isFalse();
    }

    @Test
    void shouldAllowOtherClientWhenFirstClientExhaustsItsBucket() {
        // Arrange
        InMemoryRateLimiter limiter = limiter(1, 1);
        limiter.allowRequest(CLIENT);

        // Act
        boolean allowed = limiter.allowRequest(OTHER_CLIENT);

        // Assert
        assertThat(allowed).isTrue();
    }

    private InMemoryRateLimiter limiter(int capacity, double refillRate) {
        return InMemoryRateLimiter.forTesting(capacity, refillRate, BUCKET_TTL, MAX_BUCKETS, elapsedNanos::get);
    }
}
