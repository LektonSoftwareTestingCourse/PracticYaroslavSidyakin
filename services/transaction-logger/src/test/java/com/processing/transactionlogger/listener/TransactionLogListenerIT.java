package com.processing.transactionlogger.listener;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import com.processing.transactionlogger.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(TransactionLogListenerIT.DeadLetterConfig.class)
class TransactionLogListenerIT {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withLogConsumer(frame -> appendLog("postgres", frame.getUtf8String()));
    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management-alpine")
            .withLogConsumer(frame -> appendLog("rabbitmq", frame.getUtf8String()));

    @Autowired
    private RabbitTemplate rabbitTemplate;
    @Autowired
    private TransactionRepository repository;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private RabbitAdmin admin;

    @BeforeEach
    void cleanState() {
        jdbc.execute("TRUNCATE transactions RESTART IDENTITY CASCADE");
        admin.purgeQueue(RabbitMQConfig.QUEUE);
        admin.purgeQueue(RabbitMQConfig.DLQ_QUEUE);
    }

    @Test
    void shouldDeadLetterPoisonAndStoreNextValidMessageWhenConversionFails() {
        byte[] poison = ("{\"broken-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        TransactionRequest valid = approvedTransaction();

        rabbitTemplate.send(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, new Message(poison, properties));

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            assertThat(admin.getQueueInfo(RabbitMQConfig.DLQ_QUEUE)).isNotNull();
            assertThat(admin.getQueueInfo(RabbitMQConfig.DLQ_QUEUE).getMessageCount()).isEqualTo(1);
        });
        Message deadLetter = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE);
        assertThat(deadLetter).isNotNull();
        assertThat(deadLetter.getBody()).isEqualTo(poison);
        assertThat(deadLetter.getMessageProperties().getHeaders()).containsKey("x-death");
        assertThat(admin.getQueueInfo(RabbitMQConfig.QUEUE).getMessageCount()).isZero();
        assertThat(repository.count()).isZero();

        rabbitTemplate.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, valid);

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            var found = repository.findById(valid.id());
            assertThat(found).isPresent();
            var stored = found.orElseThrow();
            assertThat(stored.getPan()).isEqualTo(valid.pan());
            assertThat(stored.getStan()).isEqualTo(valid.stan());
            assertThat(stored.getRrn()).isEqualTo(valid.rrn());
            assertThat(stored.getStatus().name()).isEqualTo("APPROVED");
            assertThat(stored.getAmount()).isEqualByComparingTo(valid.amount());
            assertThat(repository.count()).isEqualTo(1);
        });
    }

    private static TransactionRequest approvedTransaction() {
        long key = UUID.randomUUID().getMostSignificantBits() & 0x7fffffffL;
        Instant date = Instant.parse("2026-11-20T12:00:00Z");
        return new TransactionRequest(UUID.randomUUID(), "0100", String.format("%06d", key % 1000000),
                String.format("%012d", key), "400000" + String.format("%010d", key), "000000", new BigDecimal("100"),
                "643", "TERM0001", "POS", "MERCHANT0000001", "5411", "ACQ001", "ISS001", BigDecimal.ONE,
                TransactionStatus.APPROVED, null, "123456", 10, date, date);
    }

    private static void appendLog(String name, String text) {
        try {
            var path = java.nio.file.Path.of("target", "container-logs", "TransactionLogListenerIT-" + name + ".log");
            java.nio.file.Files.createDirectories(path.getParent());
            java.nio.file.Files.writeString(path, text, java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    @TestConfiguration
    static class DeadLetterConfig {
        @Bean
        DirectExchange deadLetterExchange() {
            return new DirectExchange(RabbitMQConfig.DLX_EXCHANGE, true, false);
        }

        @Bean
        Queue deadLetterQueue() {
            return QueueBuilder.durable(RabbitMQConfig.DLQ_QUEUE).ttl(60000).build();
        }

        @Bean
        Binding deadLetterBinding(DirectExchange deadLetterExchange, Queue deadLetterQueue) {
            return BindingBuilder.bind(deadLetterQueue).to(deadLetterExchange).with(RabbitMQConfig.DLQ_ROUTING_KEY);
        }
    }
}
