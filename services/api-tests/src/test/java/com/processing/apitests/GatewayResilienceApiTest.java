package com.processing.apitests;

import com.processing.apitests.support.ApiSupport;
import com.processing.apitests.support.TestData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@DisplayName("TransactionRateLimitFilter, CircuitBreakerFilter: test capacity=1, refill=0.2/s, open=1s")
class GatewayResilienceApiTest extends ApiSupport {
    @AfterEach
    void restoreDependencies() {
        given().spec(faults()).body(Map.of())
        .when().post("/reset")
        .then().statusCode(200);
    }

    @Test
    void shouldReportDegradedHealthWhenCardsHealthDependencyIsUnavailable() {
        given().spec(faults()).body(Map.of("status", 503,
                "body", Map.of("status", "down", "service", "card-management"),
                "method", "GET", "path", "/health"))
        .when().post("/faults/cards")
        .then().statusCode(200);

        given()
                .spec(limitedGateway())
        .when()
                .get("/health")
        .then()
                .statusCode(503)
                .contentType("application/json")
                .body("status", equalTo("degraded"))
                .body("service", equalTo("gateway"))
                .body("version", notNullValue())
                .body("services.cardManagement", equalTo("unavailable"))
                .body("services.authorization", equalTo("unavailable"))
                .body("services.switch", equalTo("ok"))
                .body("services.logger", equalTo("ok"));
    }

    @Test
    void shouldReturnRetryAfterAndRecoverWhenClientExhaustsTokenBucket() {
        String client = UUID.randomUUID().toString();
        Map<String, Object> request = TestData.transaction(TestData.card());
        request.put("mti", "0200");
        given().spec(limitedGateway()).header("X-Forwarded-For", UUID.randomUUID().toString()).body(request)
        .when().post("/api/transactions")
        .then().statusCode(400).body("error", equalTo("VALIDATION_ERROR"));
        given().spec(limitedGateway()).header("X-Forwarded-For", client).body(request)
        .when().post("/api/transactions")
        .then().statusCode(400).body("error", equalTo("VALIDATION_ERROR"));

        given().spec(limitedGateway()).header("X-Forwarded-For", client).body(request)
        .when().post("/api/transactions")
        .then().statusCode(429).header("Retry-After", equalTo("1"))
            .body("error", equalTo("RATE_LIMIT_EXCEEDED"))
            .body("message", equalTo("Too many requests. Try again later."))
            .body("retryAfterMs", equalTo(1000));

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(250)).untilAsserted(() ->
            given().spec(limitedGateway()).header("X-Forwarded-For", client).body(request)
            .when().post("/api/transactions")
            .then().statusCode(400).body("error", equalTo("VALIDATION_ERROR")));
    }

    @Test
    void shouldOpenAndRecoverCircuitWhenCardsDependencyFailsThreeTimes() {
        Map<String, Object> card = TestData.card();
        given().spec(faults()).body(Map.of("status", 503, "body", Map.of("message", "cards offline")))
        .when().post("/faults/cards")
        .then().statusCode(200);
        rejectCardLookup(card);
        rejectCardLookup(card);
        rejectCardLookup(card);

        given().spec(limitedGateway())
        .when().get("/api/cards/{pan}", card.get("pan"))
        .then().statusCode(503).header("Retry-After", equalTo("1"))
            .body("error", equalTo("SERVICE_UNAVAILABLE"))
            .body("serviceName", equalTo("cardManagement"));

        restoreDependencies();
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
            given().spec(limitedGateway())
            .when().get("/api/cards/{pan}", card.get("pan"))
            .then().statusCode(200).body("pan", equalTo(card.get("pan"))));
        given().spec(limitedGateway())
        .when().get("/api/cards/{pan}", card.get("pan"))
        .then().statusCode(200).body("pan", equalTo(card.get("pan")));
    }

    private void rejectCardLookup(Map<String, Object> card) {
        given().spec(limitedGateway())
        .when().get("/api/cards/{pan}", card.get("pan"))
        .then().statusCode(503).body("message", notNullValue());
    }
}
