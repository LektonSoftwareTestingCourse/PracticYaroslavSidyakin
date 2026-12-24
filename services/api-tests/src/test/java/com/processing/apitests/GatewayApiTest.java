package com.processing.apitests;

import com.processing.apitests.support.ApiSupport;
import com.processing.apitests.support.TestData;
import io.restassured.response.Response;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/** Contracts: docs/api/openapi.yaml; gateway validation and logging filters; TC-P3-01/02/10. */
class GatewayApiTest extends ApiSupport {

    @Test
    void shouldReportDownstreamHealthWhenStackIsReady() {
        given()
                .spec(gateway())
        .when()
                .get("/health")
        .then()
                .statusCode(200)
                .body("status", equalTo("ok"))
                .body("service", equalTo("gateway"))
                .body("version", notNullValue())
                .body("services.switch", equalTo("ok"))
                .body("services.authorization", equalTo("ok"))
                .body("services.cardManagement", equalTo("ok"))
                .body("services.logger", equalTo("ok"));
    }

    @Test
    void shouldMakeApprovedTransactionSearchableWhenSubmittedThroughGateway() {
        Map<String, Object> card = TestData.card(1000000, 500000, 1000000, "ACTIVE");
        Map<String, Object> request = TestData.transaction(card);
        request.put("amount", 100);
        String requestId = UUID.randomUUID().toString();

        Response response = given()
                .spec(gateway())
                .header("X-Request-Id", requestId)
                .body(request)
        .when()
                .post("/api/transactions")
        .then()
                .statusCode(200)
                .header("X-Request-Id", equalTo(requestId))
                .contentType("application/json")
                .body("stan", equalTo(request.get("stan")))
                .body("status", equalTo("APPROVED"))
                .body("responseCode", equalTo("00"))
                .body("rrn", matchesPattern("[0-9]{12}"))
                .body("authCode", matchesPattern("[A-Z0-9]{6}"))
                .body("$", hasKey("declineReason"))
                .body("declineReason", nullValue())
                .body("processingTimeMs", greaterThanOrEqualTo(0))
                .extract().response();

        String ownTransaction = "transactions.findAll { it.stan == '" + request.get("stan") + "' }";
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(250)).untilAsserted(() ->
                given().spec(gateway())
                        .queryParam("pan", card.get("pan"))
                        .queryParam("merchantId", request.get("merchantId"))
                .when().get("/api/transactions/search")
                .then().statusCode(200)
                        .body("total", equalTo(1))
                        .body(ownTransaction, hasSize(1))
                        .body(ownTransaction + "[0].rrn", equalTo(response.path("rrn")))
                        .body(ownTransaction + "[0].authCode", equalTo(response.path("authCode")))
                        .body(ownTransaction + "[0].status", equalTo("APPROVED"))
                        .body(ownTransaction + "[0].amount.toDouble()", equalTo(100.0))
                        .body(ownTransaction + "[0].pan", equalTo(card.get("pan")))
                        .body(ownTransaction + "[0].issuerId", equalTo(card.get("issuerId"))));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("invalidFields")
    void shouldIdentifyInvalidFieldWhenGatewayValidationRejectsRequest(String field, Object value, String message) {
        Map<String, Object> request = TestData.transaction(TestData.card());
        request.put(field, value);

        given()
                .spec(gateway())
                .body(request)
        .when()
                .post("/api/transactions")
        .then()
                .statusCode(400)
                .body("error", equalTo("VALIDATION_ERROR"))
                .body("serviceName", equalTo("gateway"))
                .body("message", containsString(message))
                .body("timestamp", notNullValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "", "null", "{\"transmissionDateTime\":\"not-a-date\"}"})
    void shouldRejectUnreadableBodyWhenJsonCannotRepresentAuthorization(String body) {
        given()
                .spec(gateway())
                .body(body)
        .when()
                .post("/api/transactions")
        .then()
                .statusCode(400)
                .body("error", equalTo("VALIDATION_ERROR"))
                .body("serviceName", equalTo("gateway"))
                .body("message", notNullValue());
    }

    @Test
    void shouldGenerateRequestIdWhenClientDoesNotSupplyOne() {
        Map<String, Object> card = TestData.card();

        given()
                .spec(gateway())
                .pathParam("pan", card.get("pan"))
        .when()
                .get("/api/cards/{pan}")
        .then()
                .statusCode(200)
                .header("X-Request-Id", matchesPattern("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
                .body("pan", equalTo(card.get("pan")));
    }

    @Test
    void shouldServeSameCardFromCacheWhenReadIsRepeated() {
        Map<String, Object> card = TestData.card();

        given().spec(gateway()).pathParam("pan", card.get("pan"))
        .when().get("/api/cards/{pan}")
        .then().statusCode(200)
                .header("X-Cache", equalTo("MISS"))
                .body("pan", equalTo(card.get("pan")))
                .body("availableBalance.toDouble()", equalTo(1000000.0));

        given()
                .spec(gateway())
                .pathParam("pan", card.get("pan"))
        .when()
                .get("/api/cards/{pan}")
        .then()
                .statusCode(200)
                .header("X-Cache", equalTo("HIT"))
                .body("pan", equalTo(card.get("pan")))
                .body("availableBalance.toDouble()", equalTo(1000000.0));
    }

    @Tag("defect")
    @Test
    void shouldInvalidateCachedCardWhenDeleteSucceedsThroughGateway() {
        Map<String, Object> card = TestData.card();
        given().spec(gateway()).pathParam("pan", card.get("pan"))
        .when().get("/api/cards/{pan}")
        .then().statusCode(200).header("X-Cache", equalTo("MISS"))
                .body("pan", equalTo(card.get("pan")));
        given().spec(gateway()).pathParam("pan", card.get("pan"))
        .when().delete("/api/cards/{pan}")
        .then().statusCode(204);

        given()
                .spec(gateway())
                .pathParam("pan", card.get("pan"))
        .when()
                .get("/api/cards/{pan}")
        .then()
                .statusCode(404)
                .body("error", equalTo("CardNotFoundException"))
                .body("message", containsString(card.get("pan").toString()));
    }

    @Tag("defect")
    @Test
    void shouldReturnResponseMti0110WhenAuthorizationCompletesAccordingToOpenApi() {
        Map<String, Object> request = TestData.transaction(TestData.card());

        given()
                .spec(gateway())
                .body(request)
        .when()
                .post("/api/transactions")
        .then()
                .statusCode(200)
                .body("status", equalTo("APPROVED"))
                .body("mti", equalTo("0110"));
    }

    @Tag("defect")
    @ParameterizedTest
    @ValueSource(strings = {"ABC", "6A3"})
    void shouldRejectNonnumericCurrencyWhenAuthorizationContractRequiresDigits(String currency) {
        Map<String, Object> request = TestData.transaction(TestData.card());
        request.put("currencyCode", currency);

        given()
                .spec(gateway())
                .body(request)
        .when()
                .post("/api/transactions")
        .then()
                .statusCode(400)
                .body("message", containsString("currencyCode"));
    }

    private static Stream<Arguments> invalidFields() {
        Stream<Arguments> required = Stream.of("mti", "stan", "pan", "processingCode", "currencyCode",
                        "terminalId", "merchantId", "mcc", "acquirerId")
                .flatMap(field -> Stream.of(
                        Arguments.of(field, null, "Field '" + field + "' is required"),
                        Arguments.of(field, "", "Field '" + field + "' is required"),
                        Arguments.of(field, " ", "Field '" + field + "' is required")));
        return Stream.concat(required, Stream.of(
                Arguments.of("transmissionDateTime", null, "transmissionDateTime"),
                Arguments.of("mti", "0200", "must be '0100'"),
                Arguments.of("mti", "0400", "must be '0100'"),
                Arguments.of("pan", "400000123456789", "exactly 16 digits"),
                Arguments.of("pan", "40000012345678901", "exactly 16 digits"),
                Arguments.of("pan", "400000123456789A", "exactly 16 digits"),
                Arguments.of("amount", null, "amount' is required"),
                Arguments.of("amount", 0, "amount' must be > 0"),
                Arguments.of("amount", -1, "amount' must be > 0"),
                Arguments.of("currencyCode", "64", "exactly 3 characters"),
                Arguments.of("currencyCode", "6430", "exactly 3 characters"),
                Arguments.of("mcc", "541", "exactly 4 digits"),
                Arguments.of("mcc", "54111", "exactly 4 digits"),
                Arguments.of("mcc", "541A", "exactly 4 digits")));
    }
}
