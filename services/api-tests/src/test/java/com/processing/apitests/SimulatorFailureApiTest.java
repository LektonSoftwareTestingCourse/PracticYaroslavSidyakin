package com.processing.apitests;

import com.processing.apitests.support.ApiSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** Contracts: TerminalSimulatorService/CardRegistry, terminal GlobalExceptionHandler, Merchant GatewayClient. */
class SimulatorFailureApiTest extends ApiSupport {

    @BeforeEach
    @AfterEach
    void restoreSimulationAndFaults() {
        given().spec(terminal()).when().post("/api/simulator/terminal/stop").then().statusCode(200);
        given().spec(faults()).body(Map.of()).when().post("/reset").then().statusCode(200);
    }

    @ParameterizedTest
    @MethodSource("terminalEndpoints")
    void shouldReturnUnprocessableStateWhenCardRegistryHasNoActiveCards(String endpoint, Map<String, Object> request) {
        configure("cards", 200, Map.of("total", 0, "cards", new Object[]{}), false);

        given()
                .spec(terminal())
                .body(request)
        .when()
                .post(endpoint)
        .then()
                .statusCode(422)
                .body("error", equalTo("Illegal state"))
                .body("message", equalTo("No ACTIVE cards available"))
                .body("serviceName", equalTo("terminal-simulator"))
                .body("retryAfterMs", equalTo("0"));
    }

    @ParameterizedTest
    @MethodSource("terminalEndpoints")
    void shouldReturnBadGatewayWhenCardRegistryReceivesServerError(String endpoint, Map<String, Object> request) {
        configure("cards", 503, downstreamError(), false);

        given()
                .spec(terminal())
                .body(request)
        .when()
                .post(endpoint)
        .then()
                .statusCode(502)
                .body("error", equalTo("Gateway communication error"))
                .body("message", containsString("503"))
                .body("serviceName", equalTo("terminal-simulator"))
                .body("retryAfterMs", equalTo("0"));
    }

    @ParameterizedTest
    @MethodSource("terminalEndpoints")
    void shouldReturnServiceUnavailableWhenCardRegistryConnectionIsInterrupted(String endpoint,
                                                                              Map<String, Object> request) {
        configure("cards", 503, downstreamError(), true);

        given()
                .spec(terminal())
                .body(request)
        .when()
                .post(endpoint)
        .then()
                .statusCode(503)
                .body("error", equalTo("Resource access"))
                .body("message", containsString("I/O error"))
                .body("serviceName", equalTo("terminal-simulator"))
                .body("retryAfterMs", equalTo("0"));
    }

    @Test
    void shouldPreserveDependencyOriginWhenMerchantCardLookupReturnsError() {
        configure("gateway", 503, downstreamError(), false);

        given()
                .spec(merchant())
                .body(Map.of("count", 1, "scenario", "grocery", "tps", 1))
        .when()
                .post("/api/simulator/merchant/run")
        .then()
                .statusCode(502)
                .body("error", equalTo("External service error"))
                .body("message", equalTo("Cards dependency is temporarily unavailable"))
                .body("serviceName", equalTo("card-management"))
                .body("retryAfterMs", equalTo("1000"));
    }

    @Test
    void shouldNameCardLookupWhenMerchantGatewayConnectionIsInterrupted() {
        configure("gateway", 503, downstreamError(), true);

        given()
                .spec(merchant())
                .body(Map.of("count", 1, "scenario", "grocery", "tps", 1))
        .when()
                .post("/api/simulator/merchant/run")
        .then()
                .statusCode(502)
                .body("error", equalTo("External service error"))
                .body("message", containsString("I/O error"))
                .body("serviceName", equalTo("Card management"))
                .body("retryAfterMs", equalTo("0"));
    }

    private void configure(String target, int status, Object body, boolean disconnect) {
        Map<String, Object> fault = new LinkedHashMap<>();
        fault.put("status", status);
        fault.put("body", body);
        fault.put("method", "GET");
        fault.put("path", "/api/cards");
        fault.put("disconnect", disconnect);
        given().spec(faults()).body(fault)
        .when().post("/faults/" + target)
        .then().statusCode(200);
    }

    private static Map<String, Object> downstreamError() {
        return Map.of("error", "SERVICE_UNAVAILABLE", "message", "Cards dependency is temporarily unavailable",
                "timestamp", "2026-01-01T00:00:00Z", "serviceName", "card-management", "retryAfterMs", "1000");
    }

    private static Stream<Arguments> terminalEndpoints() {
        return Stream.of(
                Arguments.of("/api/simulator/terminal/run", Map.of("count", 1, "scenario", "normal", "tps", 1)),
                Arguments.of("/api/simulator/terminal/start-continuous", Map.of("transactionType", "NORMAL", "tps", 1)));
    }
}
