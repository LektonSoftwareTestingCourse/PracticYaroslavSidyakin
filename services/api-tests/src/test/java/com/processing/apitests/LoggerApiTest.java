package com.processing.apitests;

import com.processing.apitests.support.ApiSupport;
import com.processing.apitests.support.TestData;
import io.restassured.path.json.config.JsonPathConfig;
import io.restassured.response.Response;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static io.restassured.module.jsv.JsonSchemaValidator.matchesJsonSchemaInClasspath;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.arrayWithSize;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/** Contracts: InternalTransactionController, TransactionMapper, TransactionFilter, ChartsFilter, docs/api/openapi.yaml. */
class LoggerApiTest extends ApiSupport {

    @Test
    void shouldStoreNewTransactionWhenIdentifierHasNotBeenUsed() {
        Map<String, Object> request = TestData.logTransaction();

        given()
                .spec(logger())
                .body(request)
        .when()
                .post("/api/internal/log")
        .then()
                .statusCode(201)
                .body(matchesJsonSchemaInClasspath("schemas/logger-stored.json"))
                .body("id", equalTo(request.get("id")))
                .body("status", equalTo("stored"));

        given().spec(gateway()).queryParam("pan", request.get("pan"))
                .queryParam("merchantId", request.get("merchantId"))
        .when().get("/api/transactions/search")
        .then().statusCode(200)
                .body("total", equalTo(1))
                .body("transactions", hasSize(1))
                .body("transactions[0].id", equalTo(request.get("id")))
                .body("transactions[0].status", equalTo("APPROVED"))
                .body("transactions[0].amount.toDouble()", equalTo(100.0));
    }

    @Test
    void shouldReturnExistingTransactionWhenIdenticalMessageIsDeliveredAgain() {
        Map<String, Object> request = TestData.logTransaction();
        store(request);

        given()
                .spec(logger())
                .body(request)
        .when()
                .post("/api/internal/log")
        .then()
                .statusCode(200)
                .body("id", equalTo(request.get("id")))
                .body("stan", equalTo(request.get("stan")))
                .body("pan", equalTo(request.get("pan")))
                .body("rrn", equalTo(request.get("rrn")))
                .body("status", equalTo("APPROVED"))
                .body("amount.toDouble()", equalTo(100.0))
                .body("declineReason", nullValue())
                .body("createdAt", equalTo(request.get("createdAt")));

        assertSingleStored(request);
    }

    @Test
    void shouldIgnoreDeliveryTimestampAndDecimalScaleWhenBusinessDataIsUnchanged() {
        Map<String, Object> request = TestData.logTransaction();
        store(request);
        Map<String, Object> repeated = new LinkedHashMap<>(request);
        repeated.put("createdAt", Instant.parse(request.get("createdAt").toString()).plusSeconds(60).toString());
        repeated.put("amount", new BigDecimal("100.000"));
        repeated.put("acquiringFee", new BigDecimal("0.00"));

        given()
                .spec(logger())
                .body(repeated)
        .when()
                .post("/api/internal/log")
        .then()
                .statusCode(200)
                .body("id", equalTo(request.get("id")))
                .body("amount.toDouble()", equalTo(100.0))
                .body("createdAt", equalTo(request.get("createdAt")));

        assertSingleStored(request);
    }

    @ParameterizedTest(name = "conflicting {0}")
    @MethodSource("conflictingFields")
    void shouldPreserveOriginalWhenSameIdentifierArrivesWithDifferentBusinessData(String field, Object value) {
        Map<String, Object> original = TestData.logTransaction();
        store(original);
        Map<String, Object> repeated = new LinkedHashMap<>(original);
        repeated.put(field, value);

        given()
                .spec(logger())
                .body(repeated)
        .when()
                .post("/api/internal/log")
        .then()
                .statusCode(409)
                .body("error", equalTo("Transaction conflict"))
                .body("message", allOf(containsString(original.get("id").toString()),
                        containsString("already exists with different data")))
                .body("serviceName", equalTo("transaction-logger"))
                .body("retryAfterMs", equalTo("0"));

        assertSingleStored(original);
    }

    @ParameterizedTest(name = "invalid {0}: {1}")
    @MethodSource("invalidTransactionFields")
    void shouldIdentifyValidationRuleWhenStoredTransactionIsInvalid(String field, Object value) {
        Map<String, Object> request = TestData.logTransaction();
        request.put(field, value);

        given()
                .spec(logger())
                .body(request)
        .when()
                .post("/api/internal/log")
        .then()
                .statusCode(400)
                .body("error", equalTo("Validation error"))
                .body("message", containsString(field))
                .body("serviceName", equalTo("transaction-logger"))
                .body("retryAfterMs", equalTo("0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "null", "{\"id\":\"not-a-uuid\"}", "{\"status\":\"UNKNOWN\"}"})
    void shouldRejectMalformedTransactionWhenJsonOrEnumIsUnsupported(String body) {
        given()
                .spec(logger())
                .body(body)
        .when()
                .post("/api/internal/log")
        .then()
                .statusCode(400)
                .body("error", equalTo("Invalid request body"))
                .body("message", equalTo("Request body is malformed or contains unsupported values"))
                .body("serviceName", equalTo("transaction-logger"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"status", "merchantId", "issuerId", "mcc"})
    void shouldApplyFilterWhenTransactionAttributeIsSelected(String field) {
        Map<String, Object> target = TestData.logTransaction();
        target.put("status", "DECLINED");
        target.put("declineReason", "CARD_NOT_FOUND");
        Map<String, Object> other = TestData.logTransaction();
        other.put("pan", target.get("pan"));
        other.put("issuerId", "ISS002");
        other.put("mcc", "5812");
        store(target);
        store(other);

        given()
                .spec(gateway())
                .queryParam("pan", target.get("pan"))
                .queryParam(field, target.get(field))
        .when()
                .get("/api/transactions/search")
        .then()
                .statusCode(200)
                .body("total", equalTo(1))
                .body("transactions", hasSize(1))
                .body("transactions[0].id", equalTo(target.get("id")))
                .body("transactions[0]." + field, equalTo(target.get(field)));
    }

    @Test
    void shouldReturnEmptySelectionWhenPanHasNoTransactions() {
        String pan = TestData.pan();

        given()
                .spec(gateway())
                .queryParam("pan", pan)
        .when()
                .get("/api/transactions/search")
        .then()
                .statusCode(200)
                .body("total", equalTo(0))
                .body("transactions", hasSize(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CARD_NOT_FOUND", "card_not_found", "CARD-NOT-FOUND", "card not found", "card", "found"})
    void shouldNormalizeFullTextQueryWhenSearchingDeclineReason(String query) {
        Map<String, Object> target = TestData.logTransaction();
        target.put("status", "DECLINED");
        target.put("declineReason", "CARD_NOT_FOUND");
        Map<String, Object> other = TestData.logTransaction();
        other.put("pan", target.get("pan"));
        other.put("status", "DECLINED");
        other.put("declineReason", "INSUFFICIENT_FUNDS");
        store(target);
        store(other);

        given()
                .spec(gateway())
                .queryParam("pan", target.get("pan"))
                .queryParam("declineReason", query)
        .when()
                .get("/api/transactions/search")
        .then()
                .statusCode(200)
                .body("total", equalTo(1))
                .body("transactions[0].id", equalTo(target.get("id")))
                .body("transactions[0].declineReason", equalTo("CARD_NOT_FOUND"));
    }

    @ParameterizedTest
    @MethodSource("dateFilters")
    void shouldIncludeDateBoundaryWhenOneDateFilterIsSpecified(String field, String date, List<String> expected) {
        String pan = TestData.pan();
        seedDates(pan);

        given()
                .spec(gateway())
                .queryParam("pan", pan)
                .queryParam(field, date)
        .when()
                .get("/api/transactions/search")
        .then()
                .statusCode(200)
                .body("total", equalTo(expected.size()))
                .body("transactions", hasSize(expected.size()))
                .body("transactions.transmissionDateTime", equalTo(expected));
    }

    @Test
    void shouldIncludeWholeUtcDayWhenDateRangeStartsAndEndsOnSameDate() {
        String pan = TestData.pan();
        seedDates(pan);

        given()
                .spec(gateway())
                .queryParam("pan", pan)
                .queryParam("dateFrom", "2024-02-02")
                .queryParam("dateTo", "2024-02-02")
        .when()
                .get("/api/transactions/search")
        .then()
                .statusCode(200)
                .body("total", equalTo(1))
                .body("transactions", hasSize(1))
                .body("transactions[0].transmissionDateTime", equalTo("2024-02-02T23:59:59Z"));
    }

    @ParameterizedTest(name = "pairwise {0}")
    @MethodSource("pairwiseFilters")
    void shouldCombineFiltersWhenPairwiseCombinationsAreRequested(Map<String, Object> filters,
                                                                int total, int returned, String condition) {
        String pan = TestData.pan();
        seedFilterRows(pan);

        given()
                .spec(gateway())
                .queryParam("pan", pan)
                .queryParams(filters)
        .when()
                .get("/api/transactions/search")
        .then()
                .statusCode(200)
                .body("total", equalTo(total))
                .body("transactions", hasSize(returned))
                .body("transactions.findAll { " + condition + " }", hasSize(returned));
    }

    @ParameterizedTest
    @CsvSource({"1, 0, 1, 3", "1, 1, 1, 2", "500, 0, 3, 3", "1, 3, 0, 0"})
    void shouldApplyOffsetAndLimitWhenResultsAreSortedNewestFirst(int limit, int offset, int size, int newestDay) {
        String pan = TestData.pan();
        seedDates(pan);

        given()
                .spec(gateway())
                .queryParam("pan", pan)
                .queryParam("limit", limit)
                .queryParam("offset", offset)
        .when()
                .get("/api/transactions/search")
        .then()
                .statusCode(200)
                .body("total", equalTo(3))
                .body("transactions", hasSize(size))
                .body("transactions.createdAt", equalTo(expectedDates(newestDay, size)));
    }

    @ParameterizedTest
    @CsvSource({"limit, 0", "limit, -1", "limit, 501", "offset, -1"})
    void shouldRejectPaginationWhenParameterIsOutsideAllowedBounds(String field, int value) {
        given()
                .spec(gateway())
                .queryParam(field, value)
        .when()
                .get("/api/transactions/search")
        .then()
                .statusCode(400)
                .body("error", equalTo("Validation error"))
                .body("message", containsString(field))
                .body("serviceName", equalTo("transaction-logger"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/transactions/search", "/api/transactions/export"})
    void shouldRejectDateRangeWhenStartDateIsAfterEndDate(String endpoint) {
        given()
                .spec(gateway())
                .queryParam("dateFrom", "2024-02-03")
                .queryParam("dateTo", "2024-02-01")
        .when()
                .get(endpoint)
        .then()
                .statusCode(400)
                .body("error", equalTo("Validation error"))
                .body("serviceName", equalTo("transaction-logger"));
    }

    @Test
    void shouldExportAllMatchingRowsWhenPaginationParametersAreAlsoProvided() {
        String pan = TestData.pan();
        seedDates(pan);

        String csv = given()
                .spec(gateway())
                .queryParam("pan", pan)
                .queryParam("limit", 1)
                .queryParam("offset", 1)
        .when()
                .get("/api/transactions/export")
        .then()
                .statusCode(200)
                .contentType("text/csv")
                .header("Content-Disposition", equalTo("attachment; filename=\"transactions.csv\""))
                .body(startsWith("id,mti,stan,rrn,pan,processingCode,amount,currencyCode,"))
                .body(containsString(pan))
                .extract().asString();

        assertThat(csv.split("\r\n"), arrayWithSize(4));
    }

    @Test
    void shouldExportOnlyHeaderWhenNoTransactionMatches() {
        String csv = given()
                .spec(gateway())
                .queryParam("pan", TestData.pan())
        .when()
                .get("/api/transactions/export")
        .then()
                .statusCode(200)
                .contentType("text/csv")
                .body(startsWith("id,mti,stan,rrn,pan,"))
                .extract().asString();

        assertThat(csv.split("\r\n"), arrayWithSize(1));
    }

    @Test
    void shouldExposeConsistentCountersWhenDashboardStatisticsAreRequested() {
        Map<String, Object> approved = TestData.logTransaction();
        Map<String, Object> declined = TestData.logTransaction();
        declined.put("status", "DECLINED");
        declined.put("declineReason", "CARD_NOT_FOUND");
        store(approved);
        store(declined);

        Response response = given()
                .spec(gateway())
        .when()
                .get("/api/dashboard/stats")
        .then()
                .statusCode(200)
                .body("totalTransactions", greaterThanOrEqualTo(2))
                .body("approvedCount", greaterThanOrEqualTo(1))
                .body("declinedCount", greaterThanOrEqualTo(1))
                .body("totalAmount", notNullValue())
                .body("averageAmount", notNullValue())
                .body("avgProcessingTimeMs", greaterThanOrEqualTo(0.0f))
                .body("transactionsPerMinute", greaterThanOrEqualTo(0))
                .extract().response();

        int total = response.path("totalTransactions");
        int approvedCount = response.path("approvedCount");
        int declinedCount = response.path("declinedCount");
        assertThat(total, equalTo(approvedCount + declinedCount));
        double approvalRate = response.jsonPath(JsonPathConfig.jsonPathConfig()
                .numberReturnType(JsonPathConfig.NumberReturnType.BIG_DECIMAL)).getDouble("approvalRate");
        assertThat(approvalRate, equalTo((double) approvedCount / total));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 500})
    void shouldRespectLimitWhenRecentTransactionsAreRequested(int limit) {
        Map<String, Object> transaction = TestData.logTransaction();
        transaction.put("createdAt", Instant.now().plusSeconds(220898880000L)
                .truncatedTo(java.time.temporal.ChronoUnit.MICROS).toString());
        store(transaction);

        given()
                .spec(gateway())
                .queryParam("limit", limit)
        .when()
                .get("/api/dashboard/recent")
        .then()
                .statusCode(200)
                .body("size()", greaterThanOrEqualTo(1))
                .body("size()", lessThanOrEqualTo(limit))
                .body("findAll { it.id == '" + transaction.get("id") + "' }", hasSize(1))
                .body("[0].id", equalTo(transaction.get("id")));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 501})
    void shouldRejectRecentLimitWhenOutsideAllowedBounds(int limit) {
        given()
                .spec(gateway())
                .queryParam("limit", limit)
        .when()
                .get("/api/dashboard/recent")
        .then()
                .statusCode(400)
                .body("error", equalTo("Validation error"))
                .body("message", containsString("limit"))
                .body("serviceName", equalTo("transaction-logger"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"hour", "day"})
    void shouldAggregateOwnTransactionsWhenChartWindowIsIsolated(String granularity) {
        Map<String, Object> transaction = TestData.logTransaction();
        Instant timestamp = Instant.parse("2075-01-01T00:00:00Z")
                .plusSeconds(Math.floorMod(transaction.get("id").hashCode(), 1000000) * 86400L);
        transaction.put("createdAt", timestamp.toString());
        store(transaction);

        given()
                .spec(gateway())
                .queryParam("granularity", granularity)
                .queryParam("from", timestamp.toString())
                .queryParam("to", timestamp.plusSeconds(1).toString())
        .when()
                .get("/api/dashboard/charts")
        .then()
                .statusCode(200)
                .body("size()", equalTo(1))
                .body("[0].timestamp", equalTo(timestamp.toString()))
                .body("[0].total", equalTo(1))
                .body("[0].approved", equalTo(1))
                .body("[0].declined", equalTo(0))
                .body("[0].amount.toDouble()", equalTo(100.0));
    }

    @Test
    void shouldReturnNoChartBucketsWhenWindowContainsNoData() {
        given()
                .spec(gateway())
                .queryParam("from", "1970-01-01T00:00:00Z")
                .queryParam("to", "1970-01-01T00:00:00Z")
        .when()
                .get("/api/dashboard/charts")
        .then()
                .statusCode(200)
                .body("$", hasSize(0));
    }

    @Test
    void shouldRejectChartRangeWhenFromIsAfterTo() {
        given()
                .spec(gateway())
                .queryParam("from", "2024-02-03T00:00:00Z")
                .queryParam("to", "2024-02-01T00:00:00Z")
        .when()
                .get("/api/dashboard/charts")
        .then()
                .statusCode(400)
                .body("error", equalTo("Validation error"))
                .body("serviceName", equalTo("transaction-logger"))
                .body("timestamp", notNullValue())
                .body("retryAfterMs", equalTo("0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/transactions/search", "/api/transactions/export"})
    void shouldIdentifyIntegerLimitWhenFilterBindingRejectsText(String endpoint) {
        given()
                .spec(gateway())
                .queryParam("limit", "abc")
        .when()
                .get(endpoint)
        .then()
                .statusCode(400)
                .body("error", equalTo("Validation error"))
                .body("message", allOf(containsString("limit"), containsString("int")))
                .body("serviceName", equalTo("transaction-logger"))
                .body("retryAfterMs", equalTo("0"));
    }

    @Tag("defect")
    @Test
    void shouldIdentifyRangeFieldsWhenChartFromIsAfterTo() {
        given()
                .spec(gateway())
                .queryParam("from", "2024-02-03T00:00:00Z")
                .queryParam("to", "2024-02-01T00:00:00Z")
        .when()
                .get("/api/dashboard/charts")
        .then()
                .statusCode(400)
                .body("message", allOf(containsString("from"), containsString("to")))
                .body("serviceName", equalTo("transaction-logger"));
    }

    @Tag("defect")
    @Test
    void shouldRejectNonnumericRecentLimitWhenQueryParameterRequiresInteger() {
        given()
                .spec(gateway())
                .queryParam("limit", "abc")
        .when()
                .get("/api/dashboard/recent")
        .then()
                .statusCode(400)
                .body("message", containsString("limit"))
                .body("serviceName", equalTo("transaction-logger"));
    }

    @Test
    void shouldRejectUnsupportedGranularityWhenChartsAreRequested() {
        given()
                .spec(gateway())
                .queryParam("granularity", "minute")
        .when()
                .get("/api/dashboard/charts")
        .then()
                .statusCode(400)
                .body("message", containsString("granularity"))
                .body("serviceName", equalTo("transaction-logger"));
    }

    @Tag("defect")
    @ParameterizedTest
    @CsvSource({"pan, 12345", "mcc, ABCD"})
    void shouldRejectMalformedFilterWhenOpenApiRequiresNumericFormat(String field, String value) {
        given()
                .spec(gateway())
                .queryParam(field, value)
        .when()
                .get("/api/transactions/search")
        .then()
                .statusCode(400)
                .body("message", containsString(field));
    }

    private void assertSingleStored(Map<String, Object> original) {
        given().spec(gateway()).queryParam("pan", original.get("pan"))
                .queryParam("merchantId", original.get("merchantId"))
        .when().get("/api/transactions/search")
        .then().statusCode(200)
                .body("total", equalTo(1))
                .body("transactions", hasSize(1))
                .body("transactions[0].id", equalTo(original.get("id")))
                .body("transactions[0].amount.toDouble()", equalTo(100.0))
                .body("transactions[0].status", equalTo("APPROVED"))
                .body("transactions[0].rrn", equalTo(original.get("rrn")))
                .body("transactions[0].createdAt", equalTo(original.get("createdAt")));
    }

    private void seedDates(String pan) {
        Stream.of("2024-02-01T23:59:59Z", "2024-02-02T23:59:59Z", "2024-02-03T00:00:00Z")
                .forEach(timestamp -> {
                    Map<String, Object> transaction = TestData.logTransaction();
                    transaction.put("pan", pan);
                    transaction.put("transmissionDateTime", timestamp);
                    transaction.put("createdAt", timestamp);
                    store(transaction);
                });
    }

    private void seedFilterRows(String pan) {
        Stream.of("APPROVED", "DECLINED").forEach(status ->
                Stream.of("ISS001", "ISS002").forEach(issuer ->
                        Stream.of("5411", "5812").forEach(mcc -> {
                            Map<String, Object> transaction = TestData.logTransaction();
                            transaction.put("pan", pan);
                            transaction.put("status", status);
                            transaction.put("issuerId", issuer);
                            transaction.put("mcc", mcc);
                            store(transaction);
                        })));
    }

    private static List<String> expectedDates(int newestDay, int size) {
        Map<Integer, String> dates = Map.of(1, "2024-02-01T23:59:59Z", 2, "2024-02-02T23:59:59Z",
                3, "2024-02-03T00:00:00Z");
        return Stream.iterate(newestDay, day -> day - 1).limit(size).map(dates::get).toList();
    }

    private static Stream<Arguments> conflictingFields() {
        return Stream.of(Arguments.of("amount", 101), Arguments.of("status", "DECLINED"),
                Arguments.of("mti", "0200"), Arguments.of("currencyCode", "840"),
                Arguments.of("issuerId", "ISS002"), Arguments.of("mcc", "5812"),
                Arguments.of("transmissionDateTime", "2000-01-01T00:00:00Z"));
    }

    private static Stream<Arguments> dateFilters() {
        return Stream.of(
                Arguments.of("dateFrom", "2024-02-02", List.of("2024-02-03T00:00:00Z", "2024-02-02T23:59:59Z")),
                Arguments.of("dateTo", "2024-02-02", List.of("2024-02-02T23:59:59Z", "2024-02-01T23:59:59Z")));
    }

    private static Stream<Arguments> invalidTransactionFields() {
        Stream<Arguments> required = Stream.of("id", "mti", "stan", "pan", "processingCode", "amount", "currencyCode",
                        "terminalId", "merchantId", "mcc", "acquirerId", "status", "transmissionDateTime", "createdAt")
                .map(field -> Arguments.of(field, null));
        Stream<Arguments> blank = Stream.of("mti", "stan", "pan", "processingCode", "currencyCode", "terminalId",
                        "merchantId", "mcc", "acquirerId")
                .flatMap(field -> Stream.of(Arguments.of(field, ""), Arguments.of(field, " ")));
        return Stream.concat(Stream.concat(required, blank), Stream.of(
                Arguments.of("mti", "12345"), Arguments.of("stan", "12345"), Arguments.of("stan", "1234567"),
                Arguments.of("stan", "ABCDEF"), Arguments.of("rrn", "1234567890123"),
                Arguments.of("pan", "400000123456789"), Arguments.of("pan", "40000012345678901"),
                Arguments.of("pan", "400000123456789A"), Arguments.of("processingCode", "12345"),
                Arguments.of("processingCode", "1234567"), Arguments.of("processingCode", "ABCDEF"),
                Arguments.of("amount", 0), Arguments.of("amount", -1), Arguments.of("currencyCode", "64"),
                Arguments.of("currencyCode", "6430"), Arguments.of("currencyCode", "ABC"),
                Arguments.of("terminalId", "123456789"), Arguments.of("terminalType", "12345678901"),
                Arguments.of("merchantId", "1234567890123456"), Arguments.of("mcc", "541"),
                Arguments.of("mcc", "54111"), Arguments.of("mcc", "ABCD"),
                Arguments.of("acquirerId", "12345678901"), Arguments.of("issuerId", "12345678901"),
                Arguments.of("acquiringFee", -1), Arguments.of("declineReason", "X".repeat(101)),
                Arguments.of("authCode", "1234567"), Arguments.of("processingTimeMs", -1)));
    }

    private static Stream<Arguments> pairwiseFilters() {
        return Stream.of(
                Arguments.of(Map.of(), 8, 8, "it.pan != null"),
                Arguments.of(Map.of("mcc", "5812", "limit", 1), 4, 1, "it.mcc == '5812'"),
                Arguments.of(Map.of("issuerId", "ISS002", "limit", 1), 4, 1, "it.issuerId == 'ISS002'"),
                Arguments.of(Map.of("issuerId", "ISS002", "mcc", "5812"), 2, 2,
                        "it.issuerId == 'ISS002' && it.mcc == '5812'"),
                Arguments.of(Map.of("status", "APPROVED", "limit", 1), 4, 1, "it.status == 'APPROVED'"),
                Arguments.of(Map.of("status", "APPROVED", "mcc", "5812"), 2, 2,
                        "it.status == 'APPROVED' && it.mcc == '5812'"),
                Arguments.of(Map.of("status", "APPROVED", "issuerId", "ISS002"), 2, 2,
                        "it.status == 'APPROVED' && it.issuerId == 'ISS002'"),
                Arguments.of(Map.of("status", "APPROVED", "issuerId", "ISS002", "mcc", "5812", "limit", 1), 1, 1,
                        "it.status == 'APPROVED' && it.issuerId == 'ISS002' && it.mcc == '5812'"));
    }
}
