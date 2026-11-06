package com.processing.service;

import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.support.SwitchFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import org.junit.jupiter.params.provider.Arguments;

import static org.assertj.core.api.Assertions.assertThat;

class AuthorizationRequestNormalizerTest {

    @ParameterizedTest
    @MethodSource("terminalIds")
    void shouldNormalizeTerminalIdWhenLengthVaries(String input, String expected) {
        // Arrange: each row represents one equivalence class or length boundary.

        // Act
        String normalized = AuthorizationRequestNormalizer.normalizeTerminalId(input);

        // Assert
        assertThat(normalized).isEqualTo(expected);
    }

    @ParameterizedTest
    @MethodSource("merchantIds")
    void shouldNormalizeMerchantIdWhenFormatVaries(String input, String expected) {
        // Arrange: each row represents one format or length boundary.

        // Act
        String normalized = AuthorizationRequestNormalizer.normalizeMerchantId(input);

        // Assert
        assertThat(normalized).isEqualTo(expected);
    }

    @Test
    void shouldPreserveTransactionFieldsWhenNormalizingRequest() {
        // Arrange
        AuthorizationRequest original = SwitchFixtures.request().withIssuerId("ISS001");
        AuthorizationRequest expected = SwitchFixtures.routedRequest();

        // Act
        AuthorizationRequest normalized = AuthorizationRequestNormalizer.normalize(original);

        // Assert
        assertThat(normalized).isEqualTo(expected);
        assertThat(original.terminalId()).isEqualTo("TERM001");
        assertThat(original.merchantId()).isEqualTo("MERCHANT");
    }

    private static Stream<Arguments> terminalIds() {
        return Stream.of(
                Arguments.of(null, null),
                Arguments.of("", ""),
                Arguments.of(" ", " "),
                Arguments.of("TERM001", "TERM0010"),
                Arguments.of("TERM0001", "TERM0001"),
                Arguments.of("TERM00010", "TERM0001"));
    }

    private static Stream<Arguments> merchantIds() {
        return Stream.of(
                Arguments.of(null, null),
                Arguments.of("", ""),
                Arguments.of(" ", " "),
                Arguments.of("12345678901234", "123456789012340"),
                Arguments.of("123456789012345", "123456789012345"),
                Arguments.of("MERCH00000000001", "MERCH0000000001"),
                Arguments.of("STORE00000000001", "STORE0000000000"),
                Arguments.of("MERCH10000000001", "MERCH1000000000"),
                Arguments.of("12345678901234567", "123456789012345"));
    }
}
