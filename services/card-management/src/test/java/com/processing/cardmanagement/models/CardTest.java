package com.processing.cardmanagement.models;

import com.processing.cardmanagement.exceptions.InsufficientFundsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class CardTest {
    private static final String PAN = "4000000000000002";
    private static final String RRN = "612300000001";

    @ParameterizedTest
    @EnumSource(value = CardStatus.class, names = "ACTIVE", mode = EnumSource.Mode.EXCLUDE)
    void shouldRejectReservationWhenCardIsNotActive(CardStatus status) {
        // Arrange
        var card = card(status);
        var amount = new BigDecimal("1000");

        // Act
        var failure = catchThrowable(() -> card.startReservation(amount, RRN));

        // Assert
        assertThat(failure).isInstanceOf(IllegalStateException.class);
        assertThat(card.availableBalance()).isEqualByComparingTo("100000");
    }

    @Test
    void shouldRejectReservationWhenAmountExceedsBalance() {
        // Arrange
        var card = card(CardStatus.ACTIVE);
        var amount = new BigDecimal("100001");

        // Act
        var failure = catchThrowable(() -> card.startReservation(amount, RRN));

        // Assert
        assertThat(failure).isInstanceOf(InsufficientFundsException.class);
        assertThat(card.availableBalance()).isEqualByComparingTo("100000");
    }

    @ParameterizedTest
    @CsvSource({"-1, 1000", "1000, -1", "1001, 1000"})
    void shouldRejectUpdateWhenLimitsAreInconsistent(BigDecimal dailyLimit, BigDecimal monthlyLimit) {
        // Arrange
        var card = card(CardStatus.ACTIVE);

        // Act
        var failure = catchThrowable(() -> card.withData(CardStatus.ACTIVE, dailyLimit,
                monthlyLimit, card.availableBalance()));

        // Assert
        assertThat(failure).isInstanceOf(IllegalArgumentException.class);
        assertThat(card.dailyLimit()).isEqualByComparingTo("500000");
        assertThat(card.monthlyLimit()).isEqualByComparingTo("1000000");
    }

    @ParameterizedTest
    @CsvSource({"0, 0", "1000, 1000", "1000, 1001"})
    void shouldReturnUpdatedCopyWhenLimitsAreValid(BigDecimal dailyLimit, BigDecimal monthlyLimit) {
        // Arrange
        var card = card(CardStatus.ACTIVE);

        // Act
        var updated = card.withData(CardStatus.BLOCKED, dailyLimit, monthlyLimit, new BigDecimal("5000"));

        // Assert
        assertThat(updated.status()).isEqualTo(CardStatus.BLOCKED);
        assertThat(updated.dailyLimit()).isEqualByComparingTo(dailyLimit);
        assertThat(updated.monthlyLimit()).isEqualByComparingTo(monthlyLimit);
        assertThat(updated.availableBalance()).isEqualByComparingTo("5000");
        assertThat(updated.id()).isEqualTo(card.id());
        assertThat(updated.pan()).isEqualTo(card.pan());
        assertThat(updated.createdAt()).isEqualTo(card.createdAt());
        assertThat(card.status()).isEqualTo(CardStatus.ACTIVE);
        assertThat(card.availableBalance()).isEqualByComparingTo("100000");
    }

    @Test
    void shouldReturnDeletedCopyWhenCardIsActive() {
        // Arrange
        var card = card(CardStatus.ACTIVE);

        // Act
        var deleted = card.deleted();

        // Assert
        assertThat(deleted.status()).isEqualTo(CardStatus.DELETED);
        assertThat(deleted.id()).isEqualTo(card.id());
        assertThat(deleted.pan()).isEqualTo(card.pan());
        assertThat(deleted.availableBalance()).isEqualByComparingTo(card.availableBalance());
        assertThat(card.status()).isEqualTo(CardStatus.ACTIVE);
    }

    @Test
    void shouldRejectDeletionWhenCardIsAlreadyDeleted() {
        // Arrange
        var card = card(CardStatus.DELETED);

        // Act
        var failure = catchThrowable(card::deleted);

        // Assert
        assertThat(failure).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void shouldRestoreBalanceWhenRollbackBelongsToCard() {
        // Arrange
        var card = card(CardStatus.ACTIVE, new BigDecimal("70000"));
        var rollback = rollback(PAN, new BigDecimal("30000"));

        // Act
        var restored = card.withRollback(rollback);

        // Assert
        assertThat(restored.availableBalance()).isEqualByComparingTo("100000");
        assertThat(restored.id()).isEqualTo(card.id());
        assertThat(restored.pan()).isEqualTo(card.pan());
        assertThat(restored.status()).isEqualTo(card.status());
        assertThat(restored.createdAt()).isEqualTo(card.createdAt());
        assertThat(card.availableBalance()).isEqualByComparingTo("70000");
    }

    @Test
    void shouldRejectBalanceRestorationWhenRollbackBelongsToAnotherPan() {
        // Arrange
        var card = card(CardStatus.ACTIVE);
        var rollback = rollback("5000000000000009", new BigDecimal("30000"));

        // Act
        var failure = catchThrowable(() -> card.withRollback(rollback));

        // Assert
        assertThat(failure).isInstanceOf(IllegalArgumentException.class);
        assertThat(card.availableBalance()).isEqualByComparingTo("100000");
    }

    private static Card card(CardStatus status) {
        return card(status, new BigDecimal("100000"));
    }

    private static Card card(CardStatus status, BigDecimal balance) {
        return new Card(UUID.fromString("00000000-0000-0000-0000-000000000001"),
                PAN, "400000", "IVAN IVANOV", YearMonth.of(2029, 11), status, "643",
                new BigDecimal("500000"), new BigDecimal("1000000"), balance,
                "ISSUER001", Instant.parse("2026-01-01T00:00:00Z"));
    }

    private static ReservationRollback rollback(String pan, BigDecimal amount) {
        return new ReservationRollback(UUID.fromString("00000000-0000-0000-0000-000000000002"),
                UUID.fromString("00000000-0000-0000-0000-000000000003"), pan, amount, RRN,
                Instant.parse("2026-11-15T12:00:00Z"));
    }
}
