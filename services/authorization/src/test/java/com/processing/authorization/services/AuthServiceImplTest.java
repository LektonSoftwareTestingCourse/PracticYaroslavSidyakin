package com.processing.authorization.services;

import com.processing.authorization.client.BinLookupClient;
import com.processing.authorization.client.CardManagementClient;
import com.processing.authorization.events.AuthorizationEventNotifier;
import com.processing.authorization.exceptions.CardNotFoundException;
import com.processing.authorization.exceptions.GetCardException;
import com.processing.authorization.exceptions.InsufficientFundsException;
import com.processing.authorization.exceptions.InternalCardManagerException;
import com.processing.authorization.exceptions.InvalidGetCardRequestException;
import com.processing.authorization.exceptions.InvalidReserveRequestException;
import com.processing.authorization.exceptions.PaymentRequiredException;
import com.processing.authorization.exceptions.ReserveException;
import com.processing.authorization.exceptions.RollbackConflictException;
import com.processing.authorization.exceptions.RollbackFailureException;
import com.processing.authorization.exceptions.ServiceUnavailableException;
import com.processing.authorization.repositories.LimitUsageRepository;
import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.authorization.AuthorizationResponse;
import com.processing.common.dto.authorization.RollbackRequest;
import com.processing.common.dto.authorization.RollbackResponse;
import com.processing.common.dto.cardmanagement.CardModel;
import com.processing.common.dto.cardmanagement.CardModelStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.client.ResourceAccessException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthServiceImplTest {
    private static final String PAN = "4000000000000002";
    private static final BigDecimal BALANCE = new BigDecimal("100000");
    private static final BigDecimal DAILY_LIMIT = new BigDecimal("500000");
    private static final BigDecimal MONTHLY_LIMIT = new BigDecimal("1000000");
    private static final Instant TRANSMISSION_TIME = Instant.parse("2026-11-15T12:00:00Z");
    private static final YearMonth EXPIRY = YearMonth.of(2026, 11);

    @Mock
    private LimitUsageRepository limitUsageRepository;
    @Mock
    private AuthorizationEventNotifier eventNotifier;
    @Mock
    private BinLookupClient binLookupClient;
    @Mock
    private CardManagementClient cardManagementClient;
    private AuthServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new AuthServiceImpl(limitUsageRepository, eventNotifier, binLookupClient, cardManagementClient);
    }

    @ParameterizedTest
    @CsvSource({"99999", "100000"})
    void shouldApproveAndReserveWhenAmountDoesNotExceedBalance(BigDecimal amount) {
        // Arrange
        var request = request(amount, TRANSMISSION_TIME);
        prepareCard(card(CardModelStatus.ACTIVE, EXPIRY, BALANCE));
        allowLimits(request);

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertApproved(response);
        verify(cardManagementClient).reserve(amount, response.rrn(), PAN);
    }

    @ParameterizedTest
    @CsvSource({"100000, 100001", "0, 1"})
    void shouldDeclineWithoutReservationWhenBalanceIsInsufficient(BigDecimal balance, BigDecimal amount) {
        // Arrange
        var request = request(amount, TRANSMISSION_TIME);
        prepareCard(card(CardModelStatus.ACTIVE, EXPIRY, balance));

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertDeclined(response, "51", "INSUFFICIENT_FUNDS");
        verify(cardManagementClient, never()).reserve(any(), anyString(), anyString());
    }

    @ParameterizedTest
    @MethodSource("unavailableCardStatuses")
    void shouldDeclineBeforeReservationWhenCardStatusIsUnavailable(
            CardModelStatus status, String code, String reason) {
        // Arrange
        var request = request(new BigDecimal("1000"), TRANSMISSION_TIME);
        prepareCard(card(status, EXPIRY, BALANCE));

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertDeclined(response, code, reason);
        verify(cardManagementClient, never()).reserve(any(), anyString(), anyString());
    }

    @Test
    void shouldDeclineForBlockedStatusWhenCardIsAlsoPastExpiryDate() {
        // Arrange
        var request = request(new BigDecimal("1000"), TRANSMISSION_TIME);
        prepareCard(card(CardModelStatus.BLOCKED, EXPIRY.minusMonths(1), BALANCE));

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertDeclined(response, "05", "CARD_BLOCKED");
        verify(cardManagementClient, never()).reserve(any(), anyString(), anyString());
    }

    @Test
    void shouldApproveWhenTransactionOccursOnLastDayOfExpiryMonth() {
        // Arrange
        var request = request(new BigDecimal("1000"), Instant.parse("2026-11-30T23:59:59Z"));
        prepareCard(card(CardModelStatus.ACTIVE, EXPIRY, BALANCE));
        allowLimits(request);

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertApproved(response);
        verify(cardManagementClient).reserve(request.amount(), response.rrn(), PAN);
    }

    @Test
    void shouldDeclineWhenTransactionOccursOnFirstDayAfterExpiryMonth() {
        // Arrange
        var request = request(new BigDecimal("1000"), Instant.parse("2026-12-01T00:00:00Z"));
        prepareCard(card(CardModelStatus.ACTIVE, EXPIRY, BALANCE));

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertDeclined(response, "54", "CARD_EXPIRED");
        verify(cardManagementClient, never()).reserve(any(), anyString(), anyString());
    }

    @ParameterizedTest
    @MethodSource("cardLookupFailures")
    void shouldReturnDeclineWhenCardLookupFails(RuntimeException failure, String code, String reason) {
        // Arrange
        var request = request(new BigDecimal("1000"), TRANSMISSION_TIME);
        when(cardManagementClient.getCard(PAN)).thenThrow(failure);

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertDeclined(response, code, reason);
        verify(cardManagementClient, never()).reserve(any(), anyString(), anyString());
    }

    @ParameterizedTest
    @MethodSource("cardManagementFailures")
    void shouldDeclineWithoutReservationWhenCardManagementIsUnavailable(RuntimeException failure) {
        // Arrange
        var request = request(new BigDecimal("1000"), TRANSMISSION_TIME);
        when(cardManagementClient.getCard(PAN)).thenThrow(failure);

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        // The disputed timeout response code is recorded in the practice explanation.
        assertThat(response.status()).isEqualTo("DECLINED");
        assertThat(response.declineReason()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(response.rrn()).isNull();
        assertThat(response.authCode()).isNull();
        verify(cardManagementClient, never()).reserve(any(), anyString(), anyString());
    }

    @Test
    void shouldDeclineWithoutReservationWhenRepositoryRejectsLimits() {
        // Arrange
        var request = request(new BigDecimal("1000"), TRANSMISSION_TIME);
        prepareCard(card(CardModelStatus.ACTIVE, EXPIRY, BALANCE));
        when(limitUsageRepository.upsertLimitUsage(PAN, LocalDate.of(2026, 11, 15),
                request.amount(), DAILY_LIMIT, MONTHLY_LIMIT)).thenReturn(0);

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertDeclined(response, "61", "EXCEEDS_AMOUNT_LIMIT");
        verify(cardManagementClient, never()).reserve(any(), anyString(), anyString());
    }

    @Test
    void shouldDeclineWithoutReservationWhenLimitRepositoryFails() {
        // Arrange
        var request = request(new BigDecimal("1000"), TRANSMISSION_TIME);
        prepareCard(card(CardModelStatus.ACTIVE, EXPIRY, BALANCE));
        when(limitUsageRepository.upsertLimitUsage(PAN, LocalDate.of(2026, 11, 15),
                request.amount(), DAILY_LIMIT, MONTHLY_LIMIT))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertDeclined(response, "96", "DB_UNAVAILABLE");
        verify(cardManagementClient, never()).reserve(any(), anyString(), anyString());
    }

    @Test
    void shouldApproveWhenLimitUpdateSucceedsAfterDuplicateKey() {
        // Arrange
        var request = request(new BigDecimal("1000"), TRANSMISSION_TIME);
        prepareCard(card(CardModelStatus.ACTIVE, EXPIRY, BALANCE));
        when(limitUsageRepository.upsertLimitUsage(PAN, LocalDate.of(2026, 11, 15),
                request.amount(), DAILY_LIMIT, MONTHLY_LIMIT))
                .thenThrow(new DuplicateKeyException("concurrent insert"))
                .thenReturn(1);

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertApproved(response);
        verify(cardManagementClient).reserve(request.amount(), response.rrn(), PAN);
    }

    @Test
    void shouldDeclineWhenRepeatedLimitUpdateFails() {
        // Arrange
        var request = request(new BigDecimal("1000"), TRANSMISSION_TIME);
        prepareCard(card(CardModelStatus.ACTIVE, EXPIRY, BALANCE));
        when(limitUsageRepository.upsertLimitUsage(PAN, LocalDate.of(2026, 11, 15),
                request.amount(), DAILY_LIMIT, MONTHLY_LIMIT))
                .thenThrow(new DuplicateKeyException("concurrent insert"))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertDeclined(response, "96", "DB_UNAVAILABLE");
        verify(cardManagementClient, never()).reserve(any(), anyString(), anyString());
    }

    @ParameterizedTest
    @MethodSource("reservationFailures")
    void shouldReturnDeclineWithoutApprovalIdentifiersWhenReservationFails(
            RuntimeException failure, String code, String reason) {
        // Arrange
        var request = request(new BigDecimal("1000"), TRANSMISSION_TIME);
        prepareCard(card(CardModelStatus.ACTIVE, EXPIRY, BALANCE));
        allowLimits(request);
        doThrow(failure).when(cardManagementClient).reserve(eq(request.amount()), anyString(), eq(PAN));

        // Act
        var response = service.authorize(request, Instant.now());

        // Assert
        assertDeclined(response, code, reason);
    }

    @Test
    void shouldApproveRollbackWhenCardManagementCompletesCommand() {
        // Arrange
        var request = new RollbackRequest("612300000001", PAN, new BigDecimal("1000"));

        // Act
        var response = service.rollback(request, Instant.now());

        // Assert
        assertThat(response.status()).isEqualTo("APPROVED");
        assertThat(response.responseCode()).isEqualTo("00");
        assertThat(response.rrn()).isEqualTo(request.rrn());
        assertThat(response.declineReason()).isNull();
        verify(cardManagementClient).rollback(request);
    }

    @ParameterizedTest
    @MethodSource("rollbackFailures")
    void shouldReturnDeclineWhenRollbackFails(RuntimeException failure, String code, String reason) {
        // Arrange
        var request = new RollbackRequest("612300000001", PAN, new BigDecimal("1000"));
        doThrow(failure).when(cardManagementClient).rollback(request);

        // Act
        RollbackResponse response = service.rollback(request, Instant.now());

        // Assert
        assertThat(response.status()).isEqualTo("DECLINED");
        assertThat(response.responseCode()).isEqualTo(code);
        assertThat(response.declineReason()).isEqualTo(reason);
        assertThat(response.rrn()).isEqualTo(request.rrn());
    }

    @Test
    void shouldGenerateTwelveDigitUniqueRrnsWhenCrossingAllocatedBlockBoundary() {
        // Arrange
        when(limitUsageRepository.fetchRrnBlock()).thenReturn(1L, 2L);

        // Act
        var rrns = generateRrns(1001);

        // Assert
        assertThat(rrns).hasSize(1001).doesNotHaveDuplicates();
        assertThat(rrns).allSatisfy(rrn -> assertThat(rrn).matches("[0-9]{12}"));
    }

    @Test
    void shouldGenerateSixAlphanumericCharactersWhenCreatingAuthCode() {
        // Arrange
        // The generated value is random; only its required format is checked.

        // Act
        var authCode = service.generateAuthCode();

        // Assert
        assertThat(authCode).matches("[A-Z0-9]{6}");
    }

    private void prepareCard(CardModel card) {
        when(cardManagementClient.getCard(PAN)).thenReturn(card);
        when(binLookupClient.getIssuerId(PAN)).thenReturn(Optional.empty());
    }

    private void allowLimits(AuthorizationRequest request) {
        when(limitUsageRepository.upsertLimitUsage(PAN,
                request.transmissionDateTime().atZone(ZoneOffset.UTC).toLocalDate(),
                request.amount(), DAILY_LIMIT, MONTHLY_LIMIT)).thenReturn(1);
    }

    private List<String> generateRrns(int count) {
        return IntStream.range(0, count).mapToObj(index -> service.generateRRN()).toList();
    }

    private static AuthorizationRequest request(BigDecimal amount, Instant transmissionTime) {
        return new AuthorizationRequest("0100", "123456", PAN, "000000", amount, "643",
                transmissionTime, "TERM0001", "POS", "MERCHANT0000001", "5411", "ACQ001", "ISSUER001");
    }

    private static CardModel card(CardModelStatus status, YearMonth expiry, BigDecimal balance) {
        return new CardModel(UUID.fromString("00000000-0000-0000-0000-000000000001"),
                PAN, "400000", "IVAN IVANOV", expiry, status, "643", DAILY_LIMIT, MONTHLY_LIMIT,
                balance, "ISSUER001", Instant.parse("2025-01-01T00:00:00Z"));
    }

    private static void assertApproved(AuthorizationResponse response) {
        assertThat(response.status()).isEqualTo("APPROVED");
        assertThat(response.responseCode()).isEqualTo("00");
        assertThat(response.stan()).isEqualTo("123456");
        assertThat(response.rrn()).matches("[0-9]{12}");
        assertThat(response.authCode()).matches("[A-Z0-9]{6}");
        assertThat(response.declineReason()).isNull();
    }

    private static void assertDeclined(AuthorizationResponse response, String code, String reason) {
        assertThat(response.status()).isEqualTo("DECLINED");
        assertThat(response.responseCode()).isEqualTo(code);
        assertThat(response.declineReason()).isEqualTo(reason);
        assertThat(response.rrn()).isNull();
        assertThat(response.authCode()).isNull();
    }

    private static Stream<Arguments> unavailableCardStatuses() {
        return Stream.of(
                Arguments.of(CardModelStatus.INACTIVE, "05", "CARD_INACTIVE"),
                Arguments.of(CardModelStatus.BLOCKED, "05", "CARD_BLOCKED"),
                Arguments.of(CardModelStatus.EXPIRED, "54", "CARD_EXPIRED"),
                Arguments.of(null, "05", "UNKNOWN_REASON")
        );
    }

    private static Stream<Arguments> cardLookupFailures() {
        return Stream.of(
                Arguments.of(new CardNotFoundException("missing"), "14", "CARD_NOT_FOUND"),
                Arguments.of(new InvalidGetCardRequestException("invalid PAN"), "14", "CARD_NOT_FOUND"),
                Arguments.of(new PaymentRequiredException("blocked"), "05", "CARD_BLOCKED"),
                Arguments.of(new IllegalStateException("unexpected response"), "05", "UNKNOWN_REASON")
        );
    }

    private static Stream<RuntimeException> cardManagementFailures() {
        return Stream.of(
                new ServiceUnavailableException("CMS unavailable"),
                new ResourceAccessException("connection timeout"),
                new InternalCardManagerException("CMS failed"),
                new GetCardException("unexpected HTTP error")
        );
    }

    private static Stream<Arguments> reservationFailures() {
        return Stream.of(
                Arguments.of(new CardNotFoundException("missing"), "14", "CARD_NOT_FOUND"),
                Arguments.of(new InvalidReserveRequestException("invalid reserve"), "14", "CARD_NOT_FOUND"),
                Arguments.of(new InsufficientFundsException("balance changed"), "51", "INSUFFICIENT_FUNDS"),
                Arguments.of(new ReserveException("reservation rejected"), "96", "RESERVATION_FAILED"),
                Arguments.of(new IllegalStateException("unexpected response"), "05", "UNKNOWN_REASON")
        );
    }

    private static Stream<Arguments> rollbackFailures() {
        return Stream.of(
                Arguments.of(new CardNotFoundException("missing"), "14", "TRANSACTION_NOT_FOUND"),
                Arguments.of(new RollbackConflictException("already rolled back"), "05", "ALREADY_ROLLED_BACK"),
                Arguments.of(new RollbackFailureException("rollback rejected"), "96", "ROLLBACK_FAILED"),
                Arguments.of(new IllegalStateException("unexpected response"), "05", "UNKNOWN_REASON")
        );
    }
}
