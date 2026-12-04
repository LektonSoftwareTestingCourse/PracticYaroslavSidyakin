package com.processing.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.processing.common.dto.transactionlogger.TransactionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class TransactionFlowIT {
    private static final Network NETWORK = Network.newNetwork();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final String EXCHANGE = "smp.transactions";
    private static final String QUEUE = "transaction-log";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("integration").withUsername("integration").withPassword("integration")
            .withNetwork(NETWORK).withNetworkAliases("postgres").withInitScript("integration/schemas.sql")
            .withLogConsumer(frame -> appendLog("postgres", frame.getUtf8String()));
    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management-alpine")
            .withNetwork(NETWORK).withNetworkAliases("rabbitmq")
            .withLogConsumer(frame -> appendLog("rabbitmq", frame.getUtf8String()));
    @Container
    static final GenericContainer<?> WIREMOCK = new GenericContainer<>("wiremock/wiremock:3.13.2")
            .withNetwork(NETWORK).withNetworkAliases("wiremock").withExposedPorts(8080)
            .waitingFor(Wait.forHttp("/__admin/health").forStatusCode(200))
            .withLogConsumer(frame -> appendLog("wiremock", frame.getUtf8String()));
    @Container
    static final GenericContainer<?> CARDS = databaseApplication("card-management", "cards")
            .withEnv("METRICS_SCHEDULER_ENABLED", "false").dependsOn(POSTGRES, RABBIT);
    @Container
    static final GenericContainer<?> AUTHORIZATION = databaseApplication("authorization", "auth")
            .withEnv("CARD_MGMT_URL", "http://cards:8080").withEnv("BIN_LOOKUP_URL", "http://wiremock:8080")
            .dependsOn(CARDS, WIREMOCK);
    @Container
    static final GenericContainer<?> LOGGER = databaseApplication("transaction-logger", "logger")
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true").dependsOn(POSTGRES, RABBIT);
    @Container
    static final GenericContainer<?> SWITCH = application("switch", "switch")
            .withEnv("AUTH_URL", "http://auth:8080").withEnv("LOGGER_URL", "http://logger:8080")
            .withEnv("MERCHANT_URL", "http://wiremock:8080").dependsOn(AUTHORIZATION, LOGGER, WIREMOCK)
            .waitingFor(Wait.forHttp("/actuator/health").forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(2)));

    private CachingConnectionFactory connectionFactory;
    private RabbitAdmin admin;
    private RabbitTemplate rabbit;
    private JdbcTemplate jdbc;
    private String auditQueue;
    private String pan;
    private String stan;

    @BeforeEach
    void prepareState() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword()));
        jdbc.execute("TRUNCATE cards.cards, cards.bin_issuers, cards.reservations, cards.reservation_rollbacks, "
                + "cards.outbox_event, auth.limit_usage, logger.transactions RESTART IDENTITY CASCADE");
        connectionFactory = new CachingConnectionFactory(RABBIT.getHost(), RABBIT.getAmqpPort());
        connectionFactory.setUsername(RABBIT.getAdminUsername());
        connectionFactory.setPassword(RABBIT.getAdminPassword());
        admin = new RabbitAdmin(connectionFactory);
        rabbit = new RabbitTemplate(connectionFactory);
        admin.purgeQueue(QUEUE);
        admin.purgeQueue("transaction-log-dlq");
        auditQueue = "practice6-audit-" + UUID.randomUUID();
        admin.declareQueue(new Queue(auditQueue, false, true, true));
        admin.declareBinding(new Binding(auditQueue, Binding.DestinationType.QUEUE, EXCHANGE, "transaction.log", null));
        admin.purgeQueue(auditQueue);
        request(WIREMOCK, "POST", "/__admin/reset", Map.of(), 200);
        stub("GET", "/api/bin/400000", Map.of("bin", "400000", "issuerId", "ISS001", "issuerName", "Test Bank"));
        stub("POST", "/api/simulator/merchant/fee", Map.of("acquirerFee", 7));
        request(CARDS, "POST", "/api/bins", Map.of("bin", "400000", "issuerId", "ISS001"), 201);
        JsonNode card = request(CARDS, "POST", "/api/cards", Map.of("bin", "400000", "cardholderName", "IVAN SIDYAKIN",
                "currencyCode", "643", "dailyLimit", 5000, "monthlyLimit", 20000, "initialBalance", 10000), 201);
        pan = card.path("pan").asText();
        assertThat(pan).matches("400000[0-9]{10}");
        request(CARDS, "PATCH", "/api/cards/" + pan, Map.of("status", "ACTIVE"), 200);
        stan = String.format("%06d", (UUID.randomUUID().getMostSignificantBits() & 0x7fffffffL) % 1000000);
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(admin.getQueueInfo(QUEUE).getConsumerCount()).isEqualTo(1));
    }

    @AfterEach
    void closeConnection() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @Test
    void shouldCommitAllEffectsWhenTransactionIsApproved() throws Exception {
        Map<String, Object> body = Map.ofEntries(
                Map.entry("mti", "0100"), Map.entry("stan", stan), Map.entry("pan", pan),
                Map.entry("processingCode", "000000"), Map.entry("amount", 100), Map.entry("currencyCode", "643"),
                Map.entry("transmissionDateTime", "2026-11-20T12:00:00Z"), Map.entry("terminalId", "TERM0001"),
                Map.entry("terminalType", "POS"), Map.entry("merchantId", "MERCHANT0000001"), Map.entry("mcc", "5411"),
                Map.entry("acquirerId", "ACQ001"), Map.entry("issuerId", "ISS001"));

        JsonNode response = request(SWITCH, "POST", "/api/internal/route", body, 200);

        assertThat(response.path("status").asText()).isEqualTo("APPROVED");
        assertThat(response.path("responseCode").asText()).isEqualTo("00");
        assertThat(response.path("stan").asText()).isEqualTo(stan);
        String rrn = response.path("rrn").asText();
        assertThat(rrn).matches("[0-9]{12}");
        assertThat(jdbc.queryForObject("SELECT available_balance FROM cards.cards WHERE pan = ?", BigDecimal.class, pan))
                .isEqualByComparingTo("9900");
        Map<String, Object> reservation = jdbc.queryForMap("SELECT * FROM cards.reservations WHERE pan = ? AND rrn = ?",
                pan, rrn);
        assertThat(reservation.get("status")).isEqualTo("RESERVED");
        assertThat((BigDecimal) reservation.get("reservation_amount")).isEqualByComparingTo("100");
        Map<String, Object> usage = jdbc.queryForMap("SELECT * FROM auth.limit_usage WHERE pan = ? "
                + "AND usage_date = DATE '2026-11-20'", pan);
        assertThat((BigDecimal) usage.get("daily_amount")).isEqualByComparingTo("100");
        assertThat((BigDecimal) usage.get("monthly_amount")).isEqualByComparingTo("100");
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            assertThat(jdbc.queryForList("SELECT id FROM logger.transactions WHERE pan = ? AND stan = ? AND rrn = ?",
                    pan, stan, rrn)).hasSize(1);
            Map<String, Object> stored = jdbc.queryForMap("SELECT * FROM logger.transactions "
                    + "WHERE pan = ? AND stan = ? AND rrn = ?", pan, stan, rrn);
            assertThat(stored.get("status")).isEqualTo("APPROVED");
            assertThat((BigDecimal) stored.get("amount")).isEqualByComparingTo("100");
            assertThat((BigDecimal) stored.get("acquiring_fee")).isEqualByComparingTo("7");
            assertThat(stored.get("auth_code")).isEqualTo(response.path("authCode").asText());
        });
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(admin.getQueueInfo(auditQueue).getMessageCount()).isEqualTo(1));
        Message published = rabbit.receive(auditQueue);
        assertThat(published).isNotNull();
        assertThat(published.getMessageProperties().getContentType()).isEqualTo("application/x-java-serialized-object");
        TransactionRequest event = (TransactionRequest) new SimpleMessageConverter().fromMessage(published);
        assertThat(event.pan()).isEqualTo(pan);
        assertThat(event.stan()).isEqualTo(stan);
        assertThat(event.rrn()).isEqualTo(rrn);
        assertThat(event.status().name()).isEqualTo("APPROVED");
        assertThat(event.amount()).isEqualByComparingTo("100");
        assertThat(jdbc.queryForObject("SELECT id FROM logger.transactions WHERE pan = ? AND rrn = ?",
                UUID.class, pan, rrn)).isEqualTo(event.id());
        verifyExternalCalls();
    }

    private void stub(String method, String path, Map<String, Object> response) throws Exception {
        request(WIREMOCK, "POST", "/__admin/mappings", Map.of("request", Map.of("method", method, "url", path),
                "response", Map.of("status", 200, "headers", Map.of("Content-Type", "application/json"),
                        "jsonBody", response)), 201);
    }

    private void verifyExternalCalls() throws Exception {
        JsonNode requests = request(WIREMOCK, "GET", "/__admin/requests", null, 200).path("requests");
        assertThat(requests).hasSize(2);
        assertThat(requests.findValuesAsText("url"))
                .contains("/api/bin/400000", "/api/simulator/merchant/fee");
    }

    private static JsonNode request(GenericContainer<?> container, String method, String path, Object body, int code)
            throws Exception {
        String base = "http://" + container.getHost() + ":" + container.getMappedPort(8080);
        var publisher = body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").method(method, publisher).build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(code);
        return response.body().isBlank() ? JSON.nullNode() : JSON.readTree(response.body());
    }

    private static GenericContainer<?> databaseApplication(String module, String schema) {
        return application(module, schema)
                .withEnv("SPRING_DATASOURCE_URL", "jdbc:postgresql://postgres:5432/integration?currentSchema=" + schema)
                .withEnv("SPRING_DATASOURCE_USERNAME", "integration").withEnv("SPRING_DATASOURCE_PASSWORD", "integration");
    }

    private static GenericContainer<?> application(String module, String alias) {
        Path jar = Path.of("..", module, "target", module + "-1.0.0.jar").toAbsolutePath().normalize();
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("Build executable JAR first: " + jar);
        }
        return new GenericContainer<>("eclipse-temurin:21-jre-alpine")
                .withNetwork(NETWORK).withNetworkAliases(alias).withExposedPorts(8080)
                .withCopyFileToContainer(MountableFile.forHostPath(jar), "/app/service.jar")
                .withCommand("java", "-Xms32m", "-Xmx160m", "-XX:MaxMetaspaceSize=128m",
                        "-XX:ReservedCodeCacheSize=32m", "-XX:ActiveProcessorCount=2", "-jar", "/app/service.jar")
                .withEnv("SERVER_PORT", "8080").withEnv("PORT", "8080").withEnv("SPRING_CONFIG_IMPORT", "")
                .withEnv("SPRING_RABBITMQ_HOST", "rabbitmq").withEnv("SPRING_RABBITMQ_PORT", "5672")
                .withEnv("SPRING_RABBITMQ_USERNAME", "guest").withEnv("SPRING_RABBITMQ_PASSWORD", "guest")
                .waitingFor(Wait.forHttp("/health").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)))
                .withLogConsumer(frame -> appendLog(module, frame.getUtf8String()));
    }

    private static void appendLog(String name, String text) {
        try {
            Path path = Path.of("target", "container-logs", "TransactionFlowIT-" + name + ".log");
            Files.createDirectories(path.getParent());
            Files.writeString(path, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }
}
