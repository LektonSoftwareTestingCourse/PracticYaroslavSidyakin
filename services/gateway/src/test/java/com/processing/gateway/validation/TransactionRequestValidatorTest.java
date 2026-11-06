package com.processing.gateway.validation;

import com.processing.common.dto.authorization.AuthorizationRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class TransactionRequestValidatorTest {

    private static final Instant TRANSACTION_TIME = Instant.parse("2026-01-15T12:00:00Z");
    private static final String PAN = "4000001234567890";
    private static final String BLANK_VALUE = " \t";

    private final TransactionRequestValidator validator = new TransactionRequestValidator();

    @Test
    void shouldAcceptWhenRequestIsValid() {
        // Arrange
        AuthorizationRequest request = validRequest().build();

        // Act
        Throwable error = catchThrowable(() -> validator.validate(request));

        // Assert
        assertThat(error).isNull();
    }

    @Test
    void shouldRejectWhenRequestBodyIsMissing() {
        // Arrange
        AuthorizationRequest request = null;

        // Act
        Throwable error = catchThrowable(() -> validator.validate(request));

        // Assert
        assertThat(error).isInstanceOf(TransactionValidationException.class)
                .hasMessage("Request body is required");
    }

    @ParameterizedTest(name = "missing required field: {0}")
    @MethodSource("requestsWithMissingRequiredFields")
    void shouldRejectWhenRequiredFieldIsMissing(String fieldName, AuthorizationRequest request) {
        // Arrange
        String expectedMessage = "Field '" + fieldName + "' is required";

        // Act
        Throwable error = catchThrowable(() -> validator.validate(request));

        // Assert
        assertThat(error).isInstanceOf(TransactionValidationException.class).hasMessage(expectedMessage);
    }

    @ParameterizedTest(name = "invalid mti={0}")
    @ValueSource(strings = {"0200", "0400", "0110"})
    void shouldRejectWhenMtiIsNotAuthorizationRequest(String mti) {
        // Arrange
        AuthorizationRequest request = validRequest().mti(mti).build();

        // Act
        Throwable error = catchThrowable(() -> validator.validate(request));

        // Assert
        assertThat(error).isInstanceOf(TransactionValidationException.class)
                .hasMessage("Field 'mti' must be '0100'");
    }

    @ParameterizedTest(name = "invalid PAN={0}")
    @ValueSource(strings = {"400000123456789", "40000012345678901", "400000123456789A", "400000123456789 "})
    void shouldRejectWhenPanIsNotExactlySixteenDigits(String pan) {
        // Arrange
        AuthorizationRequest request = validRequest().pan(pan).build();

        // Act
        Throwable error = catchThrowable(() -> validator.validate(request));

        // Assert
        assertThat(error).isInstanceOf(TransactionValidationException.class)
                .hasMessage("Field 'pan' must be exactly 16 digits");
    }

    @ParameterizedTest(name = "non-positive amount={0}")
    @ValueSource(strings = {"-1", "-0.01", "0", "0.00"})
    void shouldRejectWhenAmountIsNotPositive(String amount) {
        // Arrange
        AuthorizationRequest request = validRequest().amount(new BigDecimal(amount)).build();

        // Act
        Throwable error = catchThrowable(() -> validator.validate(request));

        // Assert
        assertThat(error).isInstanceOf(TransactionValidationException.class)
                .hasMessage("Field 'amount' must be > 0");
    }

    @ParameterizedTest(name = "positive amount={0}")
    @ValueSource(strings = {"0.01", "1", "1000000.00"})
    void shouldAcceptWhenAmountIsPositive(String amount) {
        // Arrange
        AuthorizationRequest request = validRequest().amount(new BigDecimal(amount)).build();

        // Act
        Throwable error = catchThrowable(() -> validator.validate(request));

        // Assert
        assertThat(error).isNull();
    }

    @ParameterizedTest(name = "invalid currency length: {0}")
    @ValueSource(strings = {"64", "6430"})
    void shouldRejectWhenCurrencyCodeLengthIsOutsideBoundary(String currencyCode) {
        // Arrange
        AuthorizationRequest request = validRequest().currencyCode(currencyCode).build();

        // Act
        Throwable error = catchThrowable(() -> validator.validate(request));

        // Assert
        assertThat(error).isInstanceOf(TransactionValidationException.class)
                .hasMessage("Field 'currencyCode' must be exactly 3 characters");
    }

    @ParameterizedTest(name = "invalid MCC={0}")
    @ValueSource(strings = {"504", "50450", "504A"})
    void shouldRejectWhenMccIsNotExactlyFourDigits(String mcc) {
        // Arrange
        AuthorizationRequest request = validRequest().mcc(mcc).build();

        // Act
        Throwable error = catchThrowable(() -> validator.validate(request));

        // Assert
        assertThat(error).isInstanceOf(TransactionValidationException.class)
                .hasMessage("Field 'mcc' must be exactly 4 digits");
    }

    @ParameterizedTest(name = "four-digit MCC={0}")
    @ValueSource(strings = {"0000", "9999"})
    void shouldAcceptWhenMccHasExactlyFourDigits(String mcc) {
        // Arrange
        AuthorizationRequest request = validRequest().mcc(mcc).build();

        // Act
        Throwable error = catchThrowable(() -> validator.validate(request));

        // Assert
        assertThat(error).isNull();
    }

    private static Stream<Arguments> requestsWithMissingRequiredFields() {
        return Stream.of(
                Arguments.of("mti", validRequest().mti(null).build()),
                Arguments.of("mti", validRequest().mti(BLANK_VALUE).build()),
                Arguments.of("stan", validRequest().stan(null).build()),
                Arguments.of("stan", validRequest().stan(BLANK_VALUE).build()),
                Arguments.of("pan", validRequest().pan(null).build()),
                Arguments.of("pan", validRequest().pan(BLANK_VALUE).build()),
                Arguments.of("processingCode", validRequest().processingCode(null).build()),
                Arguments.of("processingCode", validRequest().processingCode(BLANK_VALUE).build()),
                Arguments.of("currencyCode", validRequest().currencyCode(null).build()),
                Arguments.of("currencyCode", validRequest().currencyCode(BLANK_VALUE).build()),
                Arguments.of("terminalId", validRequest().terminalId(null).build()),
                Arguments.of("terminalId", validRequest().terminalId(BLANK_VALUE).build()),
                Arguments.of("merchantId", validRequest().merchantId(null).build()),
                Arguments.of("merchantId", validRequest().merchantId(BLANK_VALUE).build()),
                Arguments.of("mcc", validRequest().mcc(null).build()),
                Arguments.of("mcc", validRequest().mcc(BLANK_VALUE).build()),
                Arguments.of("acquirerId", validRequest().acquirerId(null).build()),
                Arguments.of("acquirerId", validRequest().acquirerId(BLANK_VALUE).build()),
                Arguments.of("transmissionDateTime", validRequest().transmissionDateTime(null).build()),
                Arguments.of("amount", validRequest().amount(null).build())
        );
    }

    private static AuthorizationRequest.AuthorizationRequestBuilder validRequest() {
        return AuthorizationRequest.builder()
                .mti("0100")
                .stan("000001")
                .pan(PAN)
                .processingCode("000000")
                .amount(new BigDecimal("1000.00"))
                .currencyCode("643")
                .transmissionDateTime(TRANSACTION_TIME)
                .terminalId("TERM0001")
                .terminalType("POS")
                .merchantId("MERCH0000000002")
                .mcc("5045")
                .acquirerId("ACQ002");
    }
}
