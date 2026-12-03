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
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.isEmptyString;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.oneOf;

/** Contracts: TerminalSimulatorController, SimulationController and their request DTOs; docs/api/openapi.yaml. */
class SimulatorApiTest extends ApiSupport {

    @Test
    void shouldReturnOneOutcomeWhenTerminalRunSubmitsOneTransaction() {
        TestData.card();

        Response response = given()
                .spec(gateway())
                .body(Map.of("count", 1, "scenario", "normal", "tps", 1))
        .when()
                .post("/api/simulator/terminal/run")
        .then()
                .statusCode(200)
                .body("totalSubmitted", equalTo(1))
                .body("transactions", hasSize(1))
                .body("transactions[0].status", oneOf("APPROVED", "DECLINED"))
                .body("elapsedMs", greaterThanOrEqualTo(0))
                .extract().response();

        int approved = response.path("approved");
        int declined = response.path("declined");
        assertThat(approved + declined, equalTo(1));
    }

    @ParameterizedTest(name = "terminal {0}: {1}")
    @MethodSource("invalidTerminalRuns")
    void shouldRejectTerminalRunWhenInputRuleIsViolated(String field, Object value) {
        Map<String, Object> request = new LinkedHashMap<>(Map.of("count", 1, "scenario", "normal", "tps", 1));
        request.put(field, value);

        given()
                .spec(gateway())
                .body(request)
        .when()
                .post("/api/simulator/terminal/run")
        .then()
                .statusCode(400)
                .body("message", containsString(field))
                .body("serviceName", equalTo("terminal-simulator"));
    }

    @Test
    void shouldRejectSecondStartAndAllowRestartWhenContinuousRunIsStopped() {
        TestData.card();
        Map<String, Object> request = Map.of("tps", 1, "transactionType", "NORMAL");

        try {
            given().spec(gateway()).body(request)
            .when().post("/api/simulator/terminal/start-continuous")
            .then().statusCode(200).body(isEmptyString());

            given().spec(gateway()).body(request)
            .when().post("/api/simulator/terminal/start-continuous")
            .then().statusCode(422)
                    .body("error", equalTo("Illegal state"))
                    .body("message", equalTo("Continuous simulation is already running!"))
                    .body("serviceName", equalTo("terminal-simulator"));

            given().spec(gateway())
            .when().post("/api/simulator/terminal/stop")
            .then().statusCode(200).body(isEmptyString());

            given().spec(gateway()).body(request)
            .when().post("/api/simulator/terminal/start-continuous")
            .then().statusCode(200).body(isEmptyString());
        } finally {
            given().spec(terminal())
            .when().post("/api/simulator/terminal/stop")
            .then().statusCode(200).body(isEmptyString());
        }
    }

    @ParameterizedTest
    @MethodSource("invalidContinuousRuns")
    void shouldRejectContinuousRunWhenInputRuleIsViolated(String field, Object value) {
        Map<String, Object> request = new LinkedHashMap<>(Map.of("tps", 1, "transactionType", "NORMAL"));
        request.put(field, value);

        given()
                .spec(gateway())
                .body(request)
        .when()
                .post("/api/simulator/terminal/start-continuous")
        .then()
                .statusCode(400)
                .body("message", containsString(field))
                .body("serviceName", equalTo("terminal-simulator"));
    }

    @Test
    void shouldKeepStopIdempotentWhenContinuousSimulationIsAlreadyStopped() {
        given().spec(terminal())
        .when().post("/api/simulator/terminal/stop")
        .then().statusCode(200);

        given()
                .spec(gateway())
        .when()
                .post("/api/simulator/terminal/stop")
        .then()
                .statusCode(200)
                .body(isEmptyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"grocery", "electronics", "restaurant", "travel"})
    void shouldReturnOneOutcomeWhenMerchantRunUsesSupportedScenario(String scenario) {
        TestData.card();

        Response response = given()
                .spec(gateway())
                .body(Map.of("count", 1, "scenario", scenario, "tps", 1))
        .when()
                .post("/api/simulator/merchant/run")
        .then()
                .statusCode(200)
                .body("totalSubmitted", equalTo(1))
                .body("transactions", hasSize(1))
                .body("transactions[0].status", oneOf("APPROVED", "DECLINED"))
                .body("elapsedMs", greaterThanOrEqualTo(0))
                .extract().response();

        int approved = response.path("approved");
        int declined = response.path("declined");
        assertThat(approved + declined, equalTo(1));
    }

    @ParameterizedTest
    @MethodSource("invalidMerchantRuns")
    void shouldRejectMerchantRunWhenInputRuleIsViolated(String field, Object value) {
        Map<String, Object> request = new LinkedHashMap<>(Map.of("count", 1, "scenario", "grocery", "tps", 1));
        request.put(field, value);

        given()
                .spec(gateway())
                .body(request)
        .when()
                .post("/api/simulator/merchant/run")
        .then()
                .statusCode(400)
                .body("error", equalTo("Invalid request"))
                .body("message", containsString(field))
                .body("serviceName", equalTo("Merchant acquirer simulator"));
    }

    @Test
    void shouldReturnNotFoundWhenRequestedMccHasNoMerchants() {
        TestData.card();

        given()
                .spec(gateway())
                .body(Map.of("count", 1, "scenario", "grocery", "mccCodes", new String[]{"0000"}, "tps", 1))
        .when()
                .post("/api/simulator/merchant/run")
        .then()
                .statusCode(404)
                .body("error", equalTo("Resource not found"))
                .body("message", containsString("Merchants with given mcc"))
                .body("serviceName", equalTo("Merchant acquirer simulator"));
    }

    @Test
    void shouldFindCalculatedFeeWhenMerchantTransactionHasBeenLogged() {
        TestData.card();
        long startedAt = Instant.now().toEpochMilli();
        Response simulation = given().spec(gateway()).body(Map.of("count", 1, "scenario", "grocery", "tps", 1))
                .when().post("/api/simulator/merchant/run")
                .then().statusCode(200).body("transactions", hasSize(1)).extract().response();
        String stan = simulation.path("transactions[0].stan");
        String selection = "transactions.findAll { it.stan == '" + stan
                + "' && it.acquiringFee != null && java.time.Instant.parse(it.createdAt).toEpochMilli() >= "
                + startedAt + " }";
        AtomicReference<Map<String, Object>> stored = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
            Response search = given().spec(gateway()).queryParam("limit", 500)
                    .queryParam("dateFrom", LocalDate.now(ZoneOffset.UTC).toString())
                    .when().get("/api/transactions/search")
                    .then().statusCode(200).body(selection, hasSize(1)).extract().response();
            stored.set(search.jsonPath().getMap(selection + "[0]"));
        });
        Map<String, Object> transaction = stored.get();
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("transmissionDateTime", transaction.get("transmissionDateTime"));
        request.put("stan", transaction.get("stan"));
        request.put("pan", transaction.get("pan"));
        request.put("terminalId", transaction.get("terminalId"));
        request.put("amount", transaction.get("amount"));

        given()
                .spec(gateway())
                .body(request)
        .when()
                .post("/api/simulator/merchant/fee")
        .then()
                .statusCode(200)
                .body("acquirerFee.toDouble()", equalTo(((Number) transaction.get("acquiringFee")).doubleValue()));
    }

    @Test
    void shouldReturnNotFoundWhenFeeDoesNotExistForTransactionKey() {
        Map<String, Object> request = feeRequest();

        given()
                .spec(gateway())
                .body(request)
        .when()
                .post("/api/simulator/merchant/fee")
        .then()
                .statusCode(404)
                .body("error", equalTo("Resource not found"))
                .body("message", containsString(request.get("stan").toString()))
                .body("serviceName", equalTo("Merchant acquirer simulator"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"transmissionDateTime", "stan", "pan", "terminalId"})
    void shouldRejectFeeLookupWhenRequiredKeyFieldIsMissing(String field) {
        Map<String, Object> request = feeRequest();
        request.put(field, null);

        given()
                .spec(gateway())
                .body(request)
        .when()
                .post("/api/simulator/merchant/fee")
        .then()
                .statusCode(400)
                .body("error", equalTo("Invalid request"))
                .body("message", containsString(field))
                .body("serviceName", equalTo("Merchant acquirer simulator"));
    }

    @Test
    void shouldExposeSeedMerchantsWhenDirectMerchantDirectoryIsRequested() {
        given()
                .spec(merchant())
        .when()
                .get("/api/simulator/merchants")
        .then()
                .statusCode(200)
                .body("size()", greaterThanOrEqualTo(1))
                .body("id", everyItem(notNullValue()))
                .body("mcc", everyItem(notNullValue()));
    }

    @Tag("defect")
    @Test
    void shouldNameScenarioWhenMerchantCannotDeserializeEnum() {
        given().spec(gateway()).body(Map.of("count", 1, "scenario", "UNKNOWN", "tps", 1))
        .when().post("/api/simulator/merchant/run")
        .then().statusCode(400)
            .body("error", equalTo("Invalid request"))
            .body("message", containsString("scenario"))
            .body("serviceName", equalTo("Merchant acquirer simulator"));
    }

    @Tag("defect")
    @ParameterizedTest
    @MethodSource("unreadableTerminalEnums")
    void shouldNameInvalidEnumFieldWhenTerminalCannotDeserializeRequest(String endpoint,
                                                                      Map<String, Object> request, String field) {
        given()
                .spec(gateway())
                .body(request)
        .when()
                .post(endpoint)
        .then()
                .statusCode(400)
                .body("error", equalTo("Invalid request format"))
                .body("message", containsString(field))
                .body("serviceName", equalTo("terminal-simulator"));
    }

    @Tag("defect")
    @Test
    void shouldRouteMerchantDirectoryWhenRequestedThroughDocumentedGatewayEndpoint() {
        given()
                .spec(gateway())
        .when()
                .get("/api/simulator/merchants")
        .then()
                .statusCode(200)
                .body("size()", greaterThanOrEqualTo(1));
    }

    @Tag("defect")
    @Test
    void shouldAcceptDocumentedTerminalStartEndpointAndReturnRunIdentifier() {
        TestData.card();

        try {
            given()
                    .spec(gateway())
                    .body(Map.of("count", 1, "scenario", "normal", "tps", 1))
            .when()
                    .post("/api/simulator/terminal/start")
            .then()
                    .statusCode(202)
                    .body("runId", notNullValue())
                    .body("status", equalTo("RUNNING"));
        } finally {
            given().spec(terminal()).when().post("/api/simulator/terminal/stop").then().statusCode(200);
        }
    }

    @Tag("defect")
    @Test
    void shouldExposeDocumentedTerminalStatusEndpoint() {
        given()
                .spec(gateway())
        .when()
                .get("/api/simulator/terminal/status")
        .then()
                .statusCode(200)
                .body("status", oneOf("RUNNING", "FINISHED", "STOPPED"))
                .body("processed", greaterThanOrEqualTo(0));
    }

    private static Map<String, Object> feeRequest() {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("transmissionDateTime", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        request.put("stan", TestData.stan());
        request.put("pan", TestData.pan());
        request.put("terminalId", "TERM0001");
        request.put("amount", 100);
        return request;
    }

    private static Stream<Arguments> invalidTerminalRuns() {
        return Stream.of(Arguments.of("count", 0), Arguments.of("count", -1), Arguments.of("tps", 0),
                Arguments.of("tps", -1), Arguments.of("scenario", null));
    }

    private static Stream<Arguments> invalidContinuousRuns() {
        return Stream.of(Arguments.of("tps", 0), Arguments.of("tps", -1),
                Arguments.of("transactionType", null));
    }

    private static Stream<Arguments> unreadableTerminalEnums() {
        return Stream.of(
                Arguments.of("/api/simulator/terminal/run",
                        Map.of("count", 1, "scenario", "UNKNOWN", "tps", 1), "scenario"),
                Arguments.of("/api/simulator/terminal/start-continuous",
                        Map.of("tps", 1, "transactionType", "UNKNOWN"), "transactionType"));
    }

    private static Stream<Arguments> invalidMerchantRuns() {
        return Stream.of(Arguments.of("count", 0), Arguments.of("count", -1), Arguments.of("tps", 0),
                Arguments.of("tps", -1), Arguments.of("scenario", null));
    }
}
