package com.processing.apitests;

import com.processing.apitests.support.ApiSupport;
import com.processing.apitests.support.TestData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

@DisplayName("AuthServiceImpl, CardManagementClientImpl, RouteService, AuthorizationClient")
class ZFaultApiTest extends ApiSupport {
    @BeforeEach
    @AfterEach
    void resetFaults() {
        given().spec(faults()).body(Map.of())
        .when().post("/reset")
        .then().statusCode(200);
    }

    @ParameterizedTest
    @CsvSource({
        "404,404,14,CARD_NOT_FOUND",
        "400,404,14,CARD_NOT_FOUND",
        "402,403,05,CARD_BLOCKED",
        "500,503,96,SERVICE_UNAVAILABLE",
        "503,503,96,SERVICE_UNAVAILABLE",
        "418,503,96,SERVICE_UNAVAILABLE"
    })
    void shouldTranslateCardLookupFailureWhenDependencyRejects(
            int downstream, int status, String code, String reason) {
        Map<String, Object> request = TestData.authorization(TestData.card());
        fault("cards", downstream, Map.of("message", "test dependency failure"), "GET", "/api/cards/*");

        given().spec(authorization()).body(request)
        .when().post("/api/internal/authorize")
        .then().statusCode(status)
            .body("status", equalTo("DECLINED"))
            .body("responseCode", equalTo(code))
            .body("declineReason", equalTo(reason))
            .body("rrn", nullValue()).body("authCode", nullValue());
    }

    @Test
    void shouldReturnUnknownReasonWhenCardDependencyOmitsStatus() {
        Map<String, Object> card = TestData.card();
        Map<String, Object> response = new LinkedHashMap<>(card);
        response.put("status", null);
        fault("cards", 200, response, "GET", "/api/cards/*");

        given().spec(authorization()).body(TestData.authorization(card))
        .when().post("/api/internal/authorize")
        .then().statusCode(400)
            .body("responseCode", equalTo("05"))
            .body("declineReason", equalTo("UNKNOWN_REASON"));
    }

    @ParameterizedTest
    @CsvSource({
        "400,404,14,CARD_NOT_FOUND",
        "404,404,14,CARD_NOT_FOUND",
        "402,422,51,INSUFFICIENT_FUNDS",
        "409,503,96,RESERVATION_FAILED",
        "500,503,96,SERVICE_UNAVAILABLE",
        "503,503,96,SERVICE_UNAVAILABLE"
    })
    void shouldTranslateReservationFailureWhenDependencyRejects(
            int downstream, int status, String code, String reason) {
        Map<String, Object> request = TestData.authorization(TestData.card());
        fault("cards", downstream, Map.of("message", "test reservation failure"), "POST", "/api/cards/*/reserve");

        given().spec(authorization()).body(request)
        .when().post("/api/internal/authorize")
        .then().statusCode(status)
            .body("status", equalTo("DECLINED"))
            .body("responseCode", equalTo(code))
            .body("declineReason", equalTo(reason));
    }

    @ParameterizedTest
    @CsvSource({
        "400,404,14,TRANSACTION_NOT_FOUND",
        "404,404,14,TRANSACTION_NOT_FOUND",
        "409,409,05,ALREADY_ROLLED_BACK",
        "500,503,96,SERVICE_UNAVAILABLE",
        "503,503,96,SERVICE_UNAVAILABLE",
        "418,503,96,ROLLBACK_FAILED"
    })
    void shouldTranslateRollbackFailureWhenDependencyRejects(
            int downstream, int status, String code, String reason) {
        Map<String, Object> card = TestData.card();
        fault("cards", downstream, Map.of("message", "test rollback failure"), "POST", "/api/cards/*/rollback");
        Map<String, Object> request = Map.of("pan", card.get("pan"), "rrn", TestData.rrn(), "amount", 100);

        given().spec(authorization()).body(request)
        .when().post("/api/internal/rollback")
        .then().statusCode(status)
            .body("status", equalTo("DECLINED"))
            .body("responseCode", equalTo(code))
            .body("declineReason", equalTo(reason));
    }

    @Test
    void shouldRetryThreeTimesWhenAuthorizationResponseIsInvalid() {
        Map<String, Object> request = TestData.transaction(TestData.card());
        fault("authorization", 503, Map.of("message", "unavailable"), "POST", "/api/internal/authorize");

        given().spec(switchService()).body(request)
        .when().post("/api/internal/route")
        .then().statusCode(200)
            .body("status", equalTo("DECLINED"))
            .body("responseCode", equalTo("05"))
            .body("declineReason", equalTo("Authorization service unavailable"));

        given().spec(faults())
        .when().get("/requests")
        .then().statusCode(200)
            .body("byPath.authorization.'POST /api/internal/authorize'", equalTo(3));
    }

    @Test
    void shouldReturnBusinessDeclineWithoutRetryWhenAuthorizationHasValidErrorBody() {
        Map<String, Object> request = TestData.transaction(TestData.card());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("mti", "0110");
        response.put("stan", request.get("stan"));
        response.put("status", "DECLINED");
        response.put("responseCode", "96");
        response.put("declineReason", "SERVICE_UNAVAILABLE");
        response.put("processingTimeMs", 0);
        fault("authorization", 503, response, "POST", "/api/internal/authorize");

        given().spec(switchService()).body(request)
        .when().post("/api/internal/route")
        .then().statusCode(200).body("responseCode", equalTo("96"))
            .body("declineReason", equalTo("SERVICE_UNAVAILABLE"));

        given().spec(faults())
        .when().get("/requests")
        .then().statusCode(200)
            .body("byPath.authorization.'POST /api/internal/authorize'", equalTo(1));
    }

    @Test
    void shouldRestoreBalanceAndKeepHistoryAbsentWhenPublicationFails() {
        Map<String, Object> card = TestData.card();
        Map<String, Object> request = TestData.transaction(card);
        given().spec(faults()).body(Map.of("enabled", false))
        .when().post("/faults/broker")
        .then().statusCode(200);

        given().spec(gateway()).body(request)
        .when().post("/api/transactions")
        .then().statusCode(200)
            .body("status", equalTo("DECLINED"))
            .body("responseCode", equalTo("96"))
            .body("declineReason", equalTo("System error"));

        given().spec(cards())
        .when().get("/api/cards/{pan}", card.get("pan"))
        .then().statusCode(200).body("availableBalance.toDouble()", equalTo(1000000.0));
        resetFaults();
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(8))
            .pollInterval(Duration.ofMillis(250)).untilAsserted(() ->
                given().spec(gateway()).queryParam("pan", card.get("pan"))
                .when().get("/api/transactions/search")
                .then().statusCode(200)
                    .body("transactions.findAll { it.stan == '" + request.get("stan") + "' }", hasSize(0)));
    }

    private void fault(String service, int status, Object body, String method, String path) {
        given().spec(faults()).body(Map.of("status", status, "body", body, "method", method, "path", path))
        .when().post("/faults/" + service)
        .then().statusCode(200);
    }
}
