package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapper;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = {"spring.config.import=", "spring.jpa.hibernate.ddl-auto=validate"})
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CardRepositoryPersistenceAdapter.class, CardExpiryDateMapper.class, CardRepositoryIT.MapperConfig.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CardRepositoryIT {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withLogConsumer(frame -> appendLog(frame.getUtf8String()));

    @Autowired
    private CardRepository repository;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    private TransactionTemplate transaction;

    @BeforeEach
    void cleanDatabase() {
        transaction = new TransactionTemplate(transactionManager);
        transaction.executeWithoutResult(status -> jdbc.execute("TRUNCATE cards, bin_issuers, reservations, "
                + "reservation_rollbacks, outbox_event RESTART IDENTITY CASCADE"));
    }

    @Test
    void shouldPreserveAllFieldsWhenCardIsCreated() {
        Card card = newCard(uniquePan());

        Card saved = transaction.execute(status -> repository.create(card));

        transaction.executeWithoutResult(status -> {
            Card found = repository.findByPan(card.pan()).orElseThrow();
            assertThat(saved).usingRecursiveComparison()
                    .withComparatorForType(BigDecimal::compareTo, BigDecimal.class).isEqualTo(card);
            assertThat(found).usingRecursiveComparison()
                    .withComparatorForType(BigDecimal::compareTo, BigDecimal.class).isEqualTo(card);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM cards", Long.class)).isEqualTo(1);
        });
    }

    @Test
    void shouldRejectDuplicatePanWhenExistingCardIsActive() {
        Card first = newCard(uniquePan());
        Card second = newCard(first.pan());
        transaction.executeWithoutResult(status -> repository.create(first));

        assertThatThrownBy(() -> transaction.execute(status -> repository.create(second)))
                .isInstanceOf(PanCollisionException.class);

        transaction.executeWithoutResult(status -> {
            assertThat(repository.findByPan(first.pan()).orElseThrow().id()).isEqualTo(first.id());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM cards", Long.class)).isEqualTo(1);
        });
    }

    @Test
    void shouldReusePanWhenPreviousCardIsDeleted() {
        Card previous = newCard(uniquePan()).deleted();
        Card replacement = newCard(previous.pan());
        transaction.executeWithoutResult(status -> repository.create(previous));

        transaction.executeWithoutResult(status -> repository.create(replacement));

        transaction.executeWithoutResult(status -> {
            assertThat(repository.findByPan(previous.pan()).orElseThrow().id()).isEqualTo(replacement.id());
            assertThat(jdbc.queryForList("SELECT id FROM cards WHERE pan = ?", UUID.class, previous.pan()))
                    .containsExactlyInAnyOrder(previous.id(), replacement.id());
            assertThat(jdbc.queryForObject("SELECT status FROM cards WHERE id = ?", String.class, previous.id()))
                    .isEqualTo("DELETED");
        });
    }

    private static Card newCard(String pan) {
        return new Card(UUID.randomUUID(), pan, pan.substring(0, 6), "IVAN SIDYAKIN", YearMonth.of(2030, 12),
                CardStatus.ACTIVE, "643", new BigDecimal("100025"), new BigDecimal("2000075"),
                new BigDecimal("900050"), "ISS001", Instant.parse("2026-01-15T10:20:30Z"));
    }

    private static String uniquePan() {
        return "400000" + String.format("%010d", UUID.randomUUID().getMostSignificantBits() & 0x7fffffffL);
    }

    private static void appendLog(String text) {
        try {
            var path = java.nio.file.Path.of("target", "container-logs", "CardRepositoryIT-postgres.log");
            java.nio.file.Files.createDirectories(path.getParent());
            java.nio.file.Files.writeString(path, text, java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    @TestConfiguration
    @ComponentScan(basePackageClasses = CardPersistenceMapper.class, useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = CardPersistenceMapper.class))
    static class MapperConfig {
    }
}
