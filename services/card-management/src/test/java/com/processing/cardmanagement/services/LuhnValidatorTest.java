package com.processing.cardmanagement.services;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class LuhnValidatorTest {
    private final LuhnValidator validator = new LuhnValidator();

    @ParameterizedTest
    @CsvSource({
            "4000000000000002, true",
            "4000000000000003, false",
            "4111111111111111, true",
            "4111111111111112, false",
            "5555555555554444, true",
            "5555555555554445, false"
    })
    void shouldRecognizeChecksumWhenPanHasKnownControlDigit(String pan, boolean expected) {
        // Arrange
        // Expected results come from fixed PAN examples, independently of generatePan.

        // Act
        boolean actual = validator.isValid(pan);

        // Assert
        assertThat(actual).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"400000", "500001", "220000"})
    void shouldGenerateValidSixteenDigitPanWhenBinIsProvided(String bin) {
        // Arrange
        // The suffix is random; the prefix, length and checksum are invariants.

        // Act
        String pan = validator.generatePan(bin);

        // Assert
        assertThat(pan).matches("[0-9]{16}").startsWith(bin);
        assertThat(validator.isValid(pan)).isTrue();
    }
}
