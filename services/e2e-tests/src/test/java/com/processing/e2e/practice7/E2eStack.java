package com.processing.e2e.practice7;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.Response;
import io.qameta.allure.Allure;
import org.awaitility.core.ConditionTimeoutException;
import org.testng.asserts.SoftAssert;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

final class E2eStack {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final RestAssuredConfig HTTP_CONFIG = RestAssuredConfig.config().httpClient(
            HttpClientConfig.httpClientConfig().setParam("http.connection.timeout", 5000)
                    .setParam("http.socket.timeout", 15000));
    private final Path evidence;
    private final String gateway = required("E2E_GATEWAY_URL");
    private final String notifications = required("E2E_NOTIFICATION_URL");
    private String pan;
    private final String stan = String.format("%06d", (UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE) % 1000000);
    private final String terminalId = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
    private final String merchantId = "MERCH" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase();

    E2eStack(String scenario) {
        evidence = Path.of(required("E2E_EVIDENCE_DIR"), scenario);
    }

    void createCard(int balance, int dailyLimit, int monthlyLimit) {
        Response created = call("create-card", gateway, "POST", "/api/cards", Map.of("bin", "400000",
                "cardholderName", "IVAN SIDYAKIN", "currencyCode", "643", "initialBalance", balance,
                "dailyLimit", dailyLimit, "monthlyLimit", monthlyLimit));
        assertEquals(created.statusCode(), 201, created.asString());
        pan = created.jsonPath().getString("pan");
        Response activated = call("activate-card", gateway, "PATCH", "/api/cards/" + pan, Map.of("status", "ACTIVE"));
        assertEquals(activated.statusCode(), 200, activated.asString());
        save("keys.json", Map.of("pan", pan, "stan", stan, "terminalId", terminalId, "merchantId", merchantId));
        snapshot("before");
    }

    Response purchase(int amount) {
        return call("purchase", gateway, "POST", "/api/transactions", Map.ofEntries(
                Map.entry("mti", "0100"), Map.entry("pan", pan), Map.entry("stan", stan),
                Map.entry("processingCode", "000000"), Map.entry("amount", amount), Map.entry("currencyCode", "643"),
                Map.entry("transmissionDateTime", "2026-12-10T10:00:00Z"), Map.entry("terminalId", terminalId),
                Map.entry("terminalType", "POS"), Map.entry("merchantId", merchantId), Map.entry("mcc", "5411"),
                Map.entry("acquirerId", "ACQ001")));
    }

    Response rollback(String label, String rrn, int amount) {
        return call(label, gateway, "POST", "/api/cards/" + pan + "/rollback",
                Map.of("rrn", rrn, "pan", pan, "amount", amount));
    }

    JsonNode card(String label) {
        Response response = call(label, gateway, "GET", "/api/cards/" + pan, null);
        assertEquals(response.statusCode(), 200, response.asString());
        return json(response.asString());
    }

    void assertTrace(SoftAssert check, String status, String rrn, int amount, String eventType) {
        waitFor(check, "Logger", () -> {
            Response response = call("logger-search", gateway, "GET", "/api/transactions/search?pan=" + pan, null);
            assertEquals(response.statusCode(), 200, response.asString());
            JsonNode rows = json(response.asString()).path("transactions");
            assertEquals(rows.size(), 1, "Logger transaction count");
            JsonNode stored = rows.get(0);
            assertEquals(stored.path("pan").asText(), pan);
            assertEquals(stored.path("stan").asText(), stan);
            assertEquals(stored.path("terminalId").asText(), terminalId);
            assertEquals(stored.path("status").asText(), status);
            assertEquals(stored.path("amount").decimalValue().intValueExact(), amount);
            assertEquals(stored.path("rrn").isNull() ? null : stored.path("rrn").asText(), rrn);
        });
        waitFor(check, "Notification " + eventType, () -> {
            Response response = call("notifications", notifications, "GET", "/api/notifications?size=500", null);
            assertEquals(response.statusCode(), 200, response.asString());
            List<JsonNode> matches = new ArrayList<>();
            for (JsonNode notification : json(response.asString()).path("content")) {
                JsonNode payload = json(notification.path("payload").asText());
                if (eventType.equals(notification.path("eventType").asText()) && pan.equals(payload.path("pan").asText())) {
                    matches.add(notification);
                }
            }
            assertEquals(matches.size(), 1, "Notification for this PAN");
            if (rrn != null && !"CardServicePatchEvent".equals(eventType)) {
                assertEquals(json(matches.getFirst().path("payload").asText()).path("rrn").asText(), rrn);
            }
        });
    }

    Map<String, List<Map<String, Object>>> snapshot(String label) {
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        result.put("cards", rows("SELECT * FROM cards WHERE pan = ?"));
        result.put("reservations", rows("SELECT * FROM reservations WHERE pan = ?"));
        result.put("reservation_rollbacks", rows("SELECT * FROM reservation_rollbacks WHERE pan = ?"));
        result.put("limit_usage", rows("SELECT * FROM limit_usage WHERE pan = ?"));
        result.put("transactions", rows("SELECT * FROM transactions WHERE pan = ?"));
        result.put("notifications", rows("SELECT * FROM card_notifications WHERE payload->>'pan' = ?"));
        save(label + "-database.json", result);
        return result;
    }

    List<Map<String, Object>> rows(String sql) {
        try (var connection = DriverManager.getConnection(required("E2E_DB_URL"), "practice7", "practice7");
             var statement = connection.prepareStatement(sql)) {
            statement.setString(1, pan);
            try (var data = statement.executeQuery()) {
                List<Map<String, Object>> result = new ArrayList<>();
                var metadata = data.getMetaData();
                while (data.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int column = 1; column <= metadata.getColumnCount(); column++) {
                        Object value = data.getObject(column);
                        row.put(metadata.getColumnLabel(column), value == null ? null : value.toString());
                    }
                    result.add(row);
                }
                return result;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException(sql, exception);
        }
    }

    void controlAuthorization(String action) throws Exception {
        Path root = Path.of(required("E2E_REPOSITORY"));
        List<String> command = new ArrayList<>(List.of("docker", "compose", "--env-file", "services/e2e-tests/stack.env",
                "-p", "practice7", "-f", "docker-compose.yaml", "-f", "services/e2e-tests/docker-compose.e2e.yml"));
        if (Boolean.parseBoolean(System.getenv("E2E_BUGS"))) {
            command.addAll(List.of("-f", "docker-compose.practice-7-bugs.yml"));
        }
        command.add(action);
        if ("stop".equals(action)) {
            command.addAll(List.of("--timeout", "1"));
        }
        command.add("authorization");
        Path log = evidence.resolve("authorization-" + action + ".log");
        Files.createDirectories(log.getParent());
        Process process = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        assertTrue(process.waitFor(30, SECONDS), "Docker control timeout");
        assertEquals(process.exitValue(), 0, "Docker control failed: " + log);
    }

    static void awaitReady() {
        await().atMost(120, SECONDS).pollInterval(500, MILLISECONDS).ignoreException(java.net.ConnectException.class)
                .untilAsserted(() -> assertEquals(given().config(HTTP_CONFIG).baseUri(required("E2E_GATEWAY_URL"))
                        .get("/health").statusCode(), 200));
    }

    private Response call(String label, String base, String method, String path, Object body) {
        save(label + "-request.json", Map.of("method", method, "url", base + path, "body", body == null ? "" : body));
        var request = given().config(HTTP_CONFIG).baseUri(base).contentType("application/json");
        if (body != null) {
            request.body(body);
        }
        Response response = request.request(method, path);
        save(label + "-response.json", Map.of("httpStatus", response.statusCode(), "body", response.asString()));
        return response;
    }

    private void waitFor(SoftAssert check, String label, Runnable assertion) {
        try {
            await().alias(label).atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(assertion::run);
        } catch (ConditionTimeoutException exception) {
            check.fail(label + ": " + exception.getMessage());
        }
    }

    void save(String filename, Object data) {
        try {
            Files.createDirectories(evidence);
            String json = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(data);
            Files.writeString(evidence.resolve(filename), json);
            Allure.addAttachment(filename, "application/json", json, "json");
        } catch (IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    private static JsonNode json(String body) {
        try {
            return JSON.readTree(body);
        } catch (IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing " + name);
        }
        return value;
    }

    String stan() {
        return stan;
    }
}
