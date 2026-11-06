package com.processing.gateway.circuitbreaker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InMemoryCircuitBreakerTest {

    private static final String SERVICE = "switch";
    private static final String OTHER_SERVICE = "card-management";
    private static final Instant START_TIME = Instant.parse("2026-01-15T12:00:00Z");
    private static final Duration OPEN_DURATION = Duration.ofSeconds(10);
    private static final int FAILURE_THRESHOLD = 3;

    @Mock
    private Clock clock;

    private InMemoryCircuitBreaker circuitBreaker;

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(START_TIME);
        circuitBreaker = InMemoryCircuitBreaker.forTesting(OPEN_DURATION, FAILURE_THRESHOLD, clock);
    }

    @Test
    void shouldAllowWhenCircuitIsClosed() {
        // Arrange
        String serviceName = SERVICE;

        // Act
        boolean allowed = circuitBreaker.allowRequest(serviceName);

        // Assert
        assertThat(allowed).isTrue();
    }

    @Test
    void shouldAllowWhenFailuresRemainBelowThreshold() {
        // Arrange
        circuitBreaker.recordFailure(SERVICE);
        circuitBreaker.recordFailure(SERVICE);

        // Act
        boolean allowed = circuitBreaker.allowRequest(SERVICE);

        // Assert
        assertThat(allowed).isTrue();
    }

    @Test
    void shouldRejectWhenFailureThresholdIsReached() {
        // Arrange
        openCircuit();

        // Act
        boolean allowed = circuitBreaker.allowRequest(SERVICE);

        // Assert
        assertThat(allowed).isFalse();
    }

    @ParameterizedTest(name = "elapsed ms={0}, allowed={1}")
    @CsvSource({"9999, false", "10000, true", "10001, true"})
    void shouldEnforceOpenTimeoutWhenCircuitIsOpen(long elapsedMillis, boolean expectedAllowed) {
        // Arrange
        openCircuit();
        when(clock.instant()).thenReturn(START_TIME.plusMillis(elapsedMillis));

        // Act
        boolean allowed = circuitBreaker.allowRequest(SERVICE);

        // Assert
        assertThat(allowed).isEqualTo(expectedAllowed);
    }

    @Test
    void shouldRejectWhenHalfOpenProbeIsAlreadyInProgress() {
        // Arrange
        startHalfOpenProbe();

        // Act
        boolean allowed = circuitBreaker.allowRequest(SERVICE);

        // Assert
        assertThat(allowed).isFalse();
    }

    @Test
    void shouldCloseWhenHalfOpenProbeSucceeds() {
        // Arrange
        startHalfOpenProbe();
        circuitBreaker.recordSuccess(SERVICE);
        circuitBreaker.allowRequest(SERVICE);

        // Act
        boolean allowed = circuitBreaker.allowRequest(SERVICE);

        // Assert
        assertThat(allowed).isTrue();
    }

    @Test
    void shouldResetFailureCountWhenRequestSucceeds() {
        // Arrange
        circuitBreaker.recordFailure(SERVICE);
        circuitBreaker.recordFailure(SERVICE);
        circuitBreaker.recordSuccess(SERVICE);
        circuitBreaker.recordFailure(SERVICE);
        circuitBreaker.recordFailure(SERVICE);

        // Act
        boolean allowed = circuitBreaker.allowRequest(SERVICE);

        // Assert
        assertThat(allowed).isTrue();
    }

    @Test
    void shouldReopenWhenHalfOpenProbeFails() {
        // Arrange
        startHalfOpenProbe();
        circuitBreaker.recordFailure(SERVICE);

        // Act
        boolean allowed = circuitBreaker.allowRequest(SERVICE);

        // Assert
        assertThat(allowed).isFalse();
    }

    @ParameterizedTest(name = "time since original failure ms={0}, allowed={1}")
    @CsvSource({"19999, false", "20000, true"})
    void shouldRestartOpenTimeoutWhenHalfOpenProbeFails(long elapsedMillis, boolean expectedAllowed) {
        // Arrange
        startHalfOpenProbe();
        circuitBreaker.recordFailure(SERVICE);
        when(clock.instant()).thenReturn(START_TIME.plusMillis(elapsedMillis));

        // Act
        boolean allowed = circuitBreaker.allowRequest(SERVICE);

        // Assert
        assertThat(allowed).isEqualTo(expectedAllowed);
    }

    @Test
    void shouldAllowNewProbeWhenPreviousProbeSlotIsReleased() {
        // Arrange
        startHalfOpenProbe();
        circuitBreaker.releaseRequest(SERVICE);

        // Act
        boolean allowed = circuitBreaker.allowRequest(SERVICE);

        // Assert
        assertThat(allowed).isTrue();
    }

    @Test
    void shouldAllowOtherServiceWhenFirstServiceCircuitIsOpen() {
        // Arrange
        openCircuit();

        // Act
        boolean allowed = circuitBreaker.allowRequest(OTHER_SERVICE);

        // Assert
        assertThat(allowed).isTrue();
    }

    private void openCircuit() {
        circuitBreaker.recordFailure(SERVICE);
        circuitBreaker.recordFailure(SERVICE);
        circuitBreaker.recordFailure(SERVICE);
    }

    private void startHalfOpenProbe() {
        openCircuit();
        when(clock.instant()).thenReturn(START_TIME.plus(OPEN_DURATION));
        circuitBreaker.allowRequest(SERVICE);
    }
}
