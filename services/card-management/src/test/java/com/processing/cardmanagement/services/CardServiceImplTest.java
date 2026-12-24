package com.processing.cardmanagement.services;

import com.processing.cardmanagement.events.CardEventNotifier;
import com.processing.cardmanagement.events.CardServicePatchEvent;
import com.processing.cardmanagement.events.CardServiceReserveEvent;
import com.processing.cardmanagement.exceptions.CardNotFoundException;
import com.processing.cardmanagement.exceptions.ReservationAlreadyExistsException;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import com.processing.cardmanagement.models.Reservation;
import com.processing.cardmanagement.models.ReservationStatus;
import com.processing.cardmanagement.options.CardServiceDefaults;
import com.processing.cardmanagement.options.CardServiceSettings;
import com.processing.cardmanagement.repositories.CardRepository;
import com.processing.cardmanagement.repositories.ReservationRepository;
import com.processing.cardmanagement.repositories.ReservationRollbackRepository;
import com.processing.cardmanagement.services.retries.RetryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CardServiceImplTest {
    private static final String PAN = "4000000000000002";
    private static final String RRN = "612300000001";

    @Mock
    private CardRepository cardRepository;
    @Mock
    private ReservationRepository reservationRepository;
    @Mock
    private ReservationRollbackRepository reservationRollbackRepository;
    @Mock
    private CardServiceSettings settings;
    @Mock
    private CardServiceDefaults defaults;
    @Mock
    private PanGenerator panGenerator;
    @Mock
    private CardEventNotifier eventNotifier;
    @Mock
    private BinIssuerService binIssuerService;
    @Mock
    private RetryService retryService;
    @Mock
    private TransactionRunner transactionRunner;
    private CardServiceImpl service;

    @BeforeEach
    void executeTransactionCallbacksSynchronously() {
        service = new CardServiceImpl(cardRepository, reservationRepository, reservationRollbackRepository,
                settings, defaults, panGenerator, eventNotifier, binIssuerService, retryService, transactionRunner);
        when(transactionRunner.runSupplier(any())).thenAnswer(invocation -> {
            Supplier<?> operation = invocation.getArgument(0);
            return operation.get();
        });
    }

    @ParameterizedTest
    @CsvSource({"30000, 70000", "100000, 0"})
    void shouldPersistReducedBalanceWhenReservationIsNew(BigDecimal amount, BigDecimal expectedBalance) {
        // Arrange
        var original = card();
        when(cardRepository.findByPanForUpdate(PAN)).thenReturn(Optional.of(original));
        when(reservationRepository.isUnique(RRN, PAN)).thenReturn(true);
        when(reservationRepository.save(any(Reservation.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(cardRepository.update(any(Card.class))).thenAnswer(invocation -> invocation.getArgument(0));

        // Act
        var result = service.reserve(PAN, amount, RRN);

        // Assert
        var savedReservation = ArgumentCaptor.forClass(Reservation.class);
        var savedCard = ArgumentCaptor.forClass(Card.class);
        verify(reservationRepository).save(savedReservation.capture());
        verify(cardRepository).update(savedCard.capture());
        assertThat(result.availableBalance()).isEqualByComparingTo(expectedBalance);
        assertThat(savedCard.getValue().availableBalance()).isEqualByComparingTo(expectedBalance);
        assertThat(savedReservation.getValue().pan()).isEqualTo(PAN);
        assertThat(savedReservation.getValue().rrn()).isEqualTo(RRN);
        assertThat(savedReservation.getValue().reservationAmount()).isEqualByComparingTo(amount);
        assertThat(savedReservation.getValue().status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(original.availableBalance()).isEqualByComparingTo("100000");
        verify(eventNotifier).notifyListeners(new CardServiceReserveEvent(PAN, RRN, amount));
    }

    @Test
    void shouldRejectWithoutWritingWhenReservationAlreadyExists() {
        // Arrange
        var amount = new BigDecimal("1000");
        when(cardRepository.findByPanForUpdate(PAN)).thenReturn(Optional.of(card()));
        when(reservationRepository.isUnique(RRN, PAN)).thenReturn(false);

        // Act
        var failure = catchThrowable(() -> service.reserve(PAN, amount, RRN));

        // Assert
        assertThat(failure).isInstanceOf(ReservationAlreadyExistsException.class);
        verify(reservationRepository, never()).save(any());
        verify(cardRepository, never()).update(any());
        verifyNoInteractions(eventNotifier);
    }

    @Test
    void shouldRejectWithoutWritingWhenCardIsMissing() {
        // Arrange
        var amount = new BigDecimal("1000");
        when(cardRepository.findByPanForUpdate(PAN)).thenReturn(Optional.empty());

        // Act
        var failure = catchThrowable(() -> service.reserve(PAN, amount, RRN));

        // Assert
        assertThat(failure).isInstanceOf(CardNotFoundException.class);
        verify(reservationRepository, never()).save(any());
        verify(cardRepository, never()).update(any());
        verifyNoInteractions(eventNotifier);
    }

    @ParameterizedTest
    @MethodSource("partialUpdates")
    void shouldPreserveUnspecifiedFieldsWhenPatchingCard(CardStatus status, BigDecimal dailyLimit,
            BigDecimal monthlyLimit, BigDecimal balance, Card expected) {
        // Arrange
        when(cardRepository.findByPanForUpdate(PAN)).thenReturn(Optional.of(card()));
        when(cardRepository.update(any(Card.class))).thenAnswer(invocation -> invocation.getArgument(0));

        // Act
        var updated = service.patchCard(PAN, status, dailyLimit, monthlyLimit, balance);

        // Assert
        var savedCard = ArgumentCaptor.forClass(Card.class);
        verify(cardRepository).update(savedCard.capture());
        assertThat(updated).isEqualTo(expected);
        assertThat(savedCard.getValue()).isEqualTo(expected);
        verify(eventNotifier).notifyListeners(new CardServicePatchEvent(PAN));
    }

    private static Stream<Arguments> partialUpdates() {
        var original = card();
        return Stream.of(
                Arguments.of(CardStatus.BLOCKED, null, null, null,
                        card(CardStatus.BLOCKED, original.dailyLimit(),
                                original.monthlyLimit(), original.availableBalance())),
                Arguments.of(null, new BigDecimal("600000"), null, null,
                        card(original.status(), new BigDecimal("600000"),
                                original.monthlyLimit(), original.availableBalance())),
                Arguments.of(null, null, new BigDecimal("2000000"), null,
                        card(original.status(), original.dailyLimit(),
                                new BigDecimal("2000000"), original.availableBalance())),
                Arguments.of(null, null, null, new BigDecimal("5000"),
                        card(original.status(), original.dailyLimit(),
                                original.monthlyLimit(), new BigDecimal("5000"))),
                Arguments.of(null, null, null, null, original)
        );
    }

    private static Card card() {
        return card(CardStatus.ACTIVE, new BigDecimal("500000"),
                new BigDecimal("1000000"), new BigDecimal("100000"));
    }

    private static Card card(CardStatus status, BigDecimal dailyLimit,
            BigDecimal monthlyLimit, BigDecimal balance) {
        return new Card(UUID.fromString("00000000-0000-0000-0000-000000000001"),
                PAN, "400000", "IVAN IVANOV", YearMonth.of(2029, 11), status, "643", dailyLimit, monthlyLimit, balance,
                "ISSUER001", Instant.parse("2026-01-01T00:00:00Z"));
    }
}
