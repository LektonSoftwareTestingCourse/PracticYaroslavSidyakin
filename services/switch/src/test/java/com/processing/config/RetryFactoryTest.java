package com.processing.config;

import com.processing.support.SwitchFixtures;
import io.github.resilience4j.retry.Retry;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.params.provider.Arguments;

import static org.assertj.core.api.Assertions.assertThat;

class RetryFactoryTest {

    @ParameterizedTest
    @CsvSource({"1, 10", "2, 20", "3, 40", "4, 40"})
    void shouldUseConfiguredBackoffWhenAttemptsIncrease(int failedAttempts, long expectedMillis) {
        // Arrange
        Retry retry = RetryFactory.authorizationRetry(SwitchFixtures.properties());

        // Act
        long interval = retry.getRetryConfig().getIntervalFunction().apply(failedAttempts);

        // Assert
        assertThat(interval).isEqualTo(expectedMillis);
    }

    @ParameterizedTest
    @MethodSource("missingBackoff")
    void shouldUseMinimumIntervalWhenBackoffIsMissing(List<Long> backoff) {
        // Arrange
        Retry retry = RetryFactory.authorizationRetry(SwitchFixtures.propertiesWithBackoff(backoff));

        // Act
        long interval = retry.getRetryConfig().getIntervalFunction().apply(1);

        // Assert
        assertThat(interval).isEqualTo(1L);
    }

    @ParameterizedTest
    @CsvSource({"1, 1", "2, 1", "3, 5"})
    void shouldClampIntervalWhenBackoffContainsNonpositiveValues(int failedAttempts, long expectedMillis) {
        // Arrange
        Retry retry = RetryFactory.authorizationRetry(SwitchFixtures.propertiesWithBackoff(List.of(-10L, 0L, 5L)));

        // Act
        long interval = retry.getRetryConfig().getIntervalFunction().apply(failedAttempts);

        // Assert
        assertThat(interval).isEqualTo(expectedMillis);
    }

    private static Stream<Arguments> missingBackoff() {
        return Stream.of(Arguments.of((Object) null), Arguments.of(List.of()));
    }
}
