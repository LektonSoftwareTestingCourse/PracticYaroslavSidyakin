package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=update")
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LimitUsageRepositoryIT {
    private static final LocalDate DATE = LocalDate.of(2026, 11, 20);
    private static final BigDecimal DAILY_LIMIT = new BigDecimal("1000");
    private static final BigDecimal MONTHLY_LIMIT = new BigDecimal("10000");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withLogConsumer(frame -> appendLog(frame.getUtf8String()));

    @Autowired
    private LimitUsageRepository repository;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    private TransactionTemplate transaction;
    private String pan;

    @BeforeEach
    void cleanDatabase() {
        transaction = new TransactionTemplate(transactionManager);
        transaction.executeWithoutResult(status -> jdbc.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE"));
        pan = "400000" + String.format("%010d", UUID.randomUUID().getMostSignificantBits() & 0x7fffffffL);
    }

    @Test
    void shouldInsertUsageWhenPairDoesNotExist() {
        BigDecimal amount = new BigDecimal("125.50");

        Integer affected = transaction.execute(status -> upsert(amount));

        transaction.executeWithoutResult(status -> {
            assertThat(affected).isEqualTo(1);
            LimitUsage usage = repository.findAll().getFirst();
            assertThat(repository.count()).isEqualTo(1);
            assertThat(usage.getId()).isNotNull();
            assertThat(usage.getPan()).isEqualTo(pan);
            assertThat(usage.getUsageDate()).isEqualTo(DATE);
            assertThat(usage.getDailyAmount()).isEqualByComparingTo(amount);
            assertThat(usage.getMonthlyAmount()).isEqualByComparingTo(amount);
        });
    }

    @Test
    void shouldIncrementSameRowWhenPairAlreadyExists() {
        UUID id = seedUsage("125.50");

        Integer affected = transaction.execute(status -> upsert(new BigDecimal("74.50")));

        assertUsage(affected, 1, id, "200.00");
    }

    @ParameterizedTest
    @CsvSource({"100, 1, 1000", "101, 0, 900"})
    void shouldRespectDailyBoundaryWhenUsageAlreadyExists(String addition, int expectedRows, String expectedAmount) {
        UUID id = seedUsage("900");

        Integer affected = transaction.execute(status -> upsert(new BigDecimal(addition)));

        assertUsage(affected, expectedRows, id, expectedAmount);
    }

    private UUID seedUsage(String amount) {
        return transaction.execute(status -> {
            assertThat(upsert(new BigDecimal(amount))).isEqualTo(1);
            return repository.findAll().getFirst().getId();
        });
    }

    private int upsert(BigDecimal amount) {
        return repository.upsertLimitUsage(pan, DATE, amount, DAILY_LIMIT, MONTHLY_LIMIT);
    }

    private void assertUsage(Integer affected, int expectedRows, UUID id, String amount) {
        transaction.executeWithoutResult(status -> {
            assertThat(affected).isEqualTo(expectedRows);
            assertThat(repository.count()).isEqualTo(1);
            LimitUsage usage = repository.findAll().getFirst();
            assertThat(usage.getId()).isEqualTo(id);
            assertThat(usage.getPan()).isEqualTo(pan);
            assertThat(usage.getUsageDate()).isEqualTo(DATE);
            assertThat(usage.getDailyAmount()).isEqualByComparingTo(amount);
            assertThat(usage.getMonthlyAmount()).isEqualByComparingTo(amount);
        });
    }

    private static void appendLog(String text) {
        try {
            var path = java.nio.file.Path.of("target", "container-logs", "LimitUsageRepositoryIT-postgres.log");
            java.nio.file.Files.createDirectories(path.getParent());
            java.nio.file.Files.writeString(path, text, java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }
}
