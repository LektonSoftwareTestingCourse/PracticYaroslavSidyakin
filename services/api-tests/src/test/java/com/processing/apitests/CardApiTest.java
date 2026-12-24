package com.processing.apitests;

import com.processing.apitests.support.ApiSupport;
import com.processing.apitests.support.TestData;
import io.restassured.http.Method;
import io.restassured.response.Response;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;

/** Sources: CardController, CardGeneratorController, BinIssuerController and tz/05-card-management.md. */
class CardApiTest extends ApiSupport {

    @Test
    void shouldCreateActiveCardWithRequestedData() {
        Map<String, Object> request = cardRequest("400000");

        Response response = given().spec(gateway()).body(request)
                .when().post("/api/cards");

        response.then().statusCode(201).contentType("application/json")
                .body("id", matchesPattern("[0-9a-fA-F-]{36}"))
                .body("pan", matchesPattern("400000[0-9]{10}"))
                .body("bin", equalTo("400000"))
                .body("cardholderName", equalTo(request.get("cardholderName")))
                .body("currencyCode", equalTo("643"))
                .body("status", equalTo("ACTIVE"))
                .body("issuerId", equalTo("ISS001"))
                .body("createdAt", notNullValue());
        assertThat(response.jsonPath().getLong("availableBalance"), equalTo(1000L));
        assertThat(response.jsonPath().getLong("dailyLimit"), equalTo(10000L));
        assertThat(response.jsonPath().getLong("monthlyLimit"), equalTo(100000L));
        assertThat(response.jsonPath().getString("expiryDate"), equalTo(YearMonth.now().plusYears(3).toString()));
    }

    @Test
    void shouldReturnNotFoundWhenCreatingCardForUnknownBin() {
        String bin = unusedBin();
        Map<String, Object> request = cardRequest(bin);

        Response response = given().spec(cards()).body(request).when().post("/api/cards");

        cardError(response, 404, "BinNotFoundException", containsString("Unknown BIN: " + bin));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "INACTIVE", "BLOCKED", "EXPIRED"})
    void shouldReadCardInEachPublicStatus(String status) {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, status);

        Response response = given().spec(gateway())
                .when().get("/api/cards/{pan}", card.get("pan"));

        response.then().statusCode(200).body("id", equalTo(card.get("id")))
                .body("pan", equalTo(card.get("pan"))).body("status", equalTo(status))
                .body("dailyLimit", notNullValue()).body("monthlyLimit", notNullValue());
        assertThat(response.jsonPath().getLong("availableBalance"), equalTo(1000L));
    }

    @Test
    void shouldReturnOwnServiceErrorWhenCardDoesNotExist() {
        String pan = TestData.pan();

        Response response = given().spec(gateway()).when().get("/api/cards/{pan}", pan);

        cardError(response, 404, "CardNotFoundException", containsString("not found"));
    }

    @Test
    void shouldHideDeletedCardFromReadAndList() {
        String bin = createBin();
        Map<String, Object> card = createCard(bin);

        Response response = given().spec(gateway()).when().delete("/api/cards/{pan}", card.get("pan"));

        response.then().statusCode(204).body(equalTo(""));
        cardError(given().spec(cards()).when().get("/api/cards/{pan}", card.get("pan")),
                404, "CardNotFoundException", containsString("not found"));
        given().spec(cards()).queryParam("bin", bin).when().get("/api/cards")
                .then().statusCode(200).body("total", equalTo(0)).body("cards", empty());
    }

    @Test
    void shouldReturnNotFoundWhenDeletingAlreadyDeletedCard() {
        Map<String, Object> card = TestData.card();
        given().spec(cards()).when().delete("/api/cards/{pan}", card.get("pan")).then().statusCode(204);

        Response response = given().spec(cards()).when().delete("/api/cards/{pan}", card.get("pan"));

        cardError(response, 404, "CardNotFoundException", containsString("not found"));
    }

    @ParameterizedTest
    @MethodSource("invalidCardFields")
    void shouldRejectInvalidCardField(String field, Object value, Matcher<?> message) {
        Map<String, Object> request = cardRequest("400000");
        request.put(field, value);

        Response response = given().spec(cards()).body(request).when().post("/api/cards");

        cardError(response, 400, "MethodArgumentNotValidException", message);
    }

    @Test
    void shouldAllowZeroCardLimits() {
        Map<String, Object> request = cardRequest("400000");
        request.put("dailyLimit", 0);
        request.put("monthlyLimit", 0);

        Response response = given().spec(cards()).body(request).when().post("/api/cards");

        response.then().statusCode(201).body("dailyLimit", equalTo(0)).body("monthlyLimit", equalTo(0));
    }

    @ParameterizedTest
    @MethodSource("invalidPanOperations")
    void shouldRejectInvalidPanForEachCardOperation(Method method, String suffix, String pan) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", 1);
        body.put("rrn", TestData.rrn());
        body.put("pan", TestData.pan());

        Response response = given().spec(cards()).body(body)
                .when().request(method, "/api/cards/" + pan + suffix);

        cardError(response, 400, "ConstraintViolationException", containsString("PAN number must contain exactly 16 digits"));
    }

    @ParameterizedTest
    @MethodSource("patches")
    void shouldPreserveOtherFieldsWhenPatchingOneField(String field, Object value) {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");
        Map<String, Object> request = Map.of(field, value);

        Response response = given().spec(gateway()).body(request)
                .when().patch("/api/cards/{pan}", card.get("pan"));

        response.then().statusCode(200).body("id", equalTo(card.get("id")))
                .body("pan", equalTo(card.get("pan")))
                .body("status", equalTo(request.getOrDefault("status", "ACTIVE")));
        assertThat(response.jsonPath().getLong("dailyLimit"),
                equalTo(((Number) request.getOrDefault("dailyLimit", 10000)).longValue()));
        assertThat(response.jsonPath().getLong("monthlyLimit"),
                equalTo(((Number) request.getOrDefault("monthlyLimit", 100000)).longValue()));
        assertThat(response.jsonPath().getLong("availableBalance"),
                equalTo(((Number) request.getOrDefault("availableBalance", 1000)).longValue()));
    }

    @Test
    void shouldKeepCardUnchangedWhenPatchIsEmpty() {
        Map<String, Object> card = TestData.card();

        Response response = given().spec(cards()).body(Map.of())
                .when().patch("/api/cards/{pan}", card.get("pan"));

        response.then().statusCode(200).body("id", equalTo(card.get("id")))
                .body("status", equalTo(card.get("status")));
        assertThat(response.jsonPath().getLong("availableBalance"),
                equalTo(((Number) card.get("availableBalance")).longValue()));
    }

    @ParameterizedTest
    @CsvSource({"dailyLimit, -1", "monthlyLimit, -1"})
    void shouldRejectNegativePatchedLimit(String field, long value) {
        Map<String, Object> card = TestData.card();

        Response response = given().spec(cards()).body(Map.of(field, value))
                .when().patch("/api/cards/{pan}", card.get("pan"));

        cardError(response, 400, "MethodArgumentNotValidException", containsString("can not be negative"));
    }

    @ParameterizedTest
    @CsvSource({"dailyLimit, 100001", "monthlyLimit, 9999"})
    void shouldRejectInconsistentPatchedLimits(String field, long value) {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");

        Response response = given().spec(cards()).body(Map.of(field, value))
                .when().patch("/api/cards/{pan}", card.get("pan"));

        cardError(response, 400, "IllegalArgumentException", containsString("Daily limit can not be larger"));
    }

    @Test
    void shouldReturnNotFoundWhenPatchingMissingCard() {
        String pan = TestData.pan();

        Response response = given().spec(cards()).body(Map.of("status", "BLOCKED"))
                .when().patch("/api/cards/{pan}", pan);

        cardError(response, 404, "CardNotFoundException", containsString("not found"));
    }

    @ParameterizedTest
    @CsvSource({"1, 999", "1000, 0"})
    void shouldReserveAmountIncludingWholeBalance(long amount, long balance) {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");

        Response response = given().spec(gateway()).body(Map.of("amount", amount, "rrn", TestData.rrn()))
                .when().post("/api/cards/{pan}/reserve", card.get("pan"));

        response.then().statusCode(200).body("pan", equalTo(card.get("pan"))).body("status", equalTo("ACTIVE"));
        assertThat(response.jsonPath().getLong("availableBalance"), equalTo(balance));
    }

    @Test
    void shouldRejectReservationAboveBalance() {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");

        Response response = given().spec(cards()).body(Map.of("amount", 1001, "rrn", TestData.rrn()))
                .when().post("/api/cards/{pan}/reserve", card.get("pan"));

        cardError(response, 402, "InsufficientFundsException", containsString("funds"));
        assertBalance(card, 1000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"INACTIVE", "BLOCKED", "EXPIRED"})
    void shouldRejectReservationForUnavailableCardStatus(String status) {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, status);

        Response response = given().spec(cards()).body(Map.of("amount", 1, "rrn", TestData.rrn()))
                .when().post("/api/cards/{pan}/reserve", card.get("pan"));

        cardError(response, 409, "IllegalStateException", containsString(status));
        assertBalance(card, 1000);
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 11})
    void shouldNotDebitAgainWhenReservationKeyIsRepeated(int repeatedAmount) {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");
        String rrn = reserve(card, 10);

        Response response = given().spec(cards()).body(Map.of("amount", repeatedAmount, "rrn", rrn))
                .when().post("/api/cards/{pan}/reserve", card.get("pan"));

        cardError(response, 409, "ReservationAlreadyExistsException", containsString("already exists"));
        assertBalance(card, 990);
    }

    @ParameterizedTest
    @MethodSource("invalidReservationFields")
    void shouldRejectInvalidReservationField(String field, Object value, Matcher<?> message) {
        Map<String, Object> card = TestData.card();
        Map<String, Object> body = new LinkedHashMap<>(Map.of("amount", 1, "rrn", TestData.rrn()));
        body.put(field, value);

        Response response = given().spec(cards()).body(body)
                .when().post("/api/cards/{pan}/reserve", card.get("pan"));

        cardError(response, 400, "MethodArgumentNotValidException", message);
    }

    @Test
    void shouldReturnNotFoundWhenReservingMissingCard() {
        String pan = TestData.pan();

        Response response = given().spec(cards()).body(Map.of("amount", 1, "rrn", TestData.rrn()))
                .when().post("/api/cards/{pan}/reserve", pan);

        cardError(response, 404, "CardNotFoundException", containsString("not found"));
    }

    @Test
    void shouldRestoreBalanceWhenRollingBackReservation() {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");
        String rrn = reserve(card, 100);

        Response response = given().spec(gateway()).body(rollback(card, rrn, 100))
                .when().post("/api/cards/{pan}/rollback", card.get("pan"));

        response.then().statusCode(200).body("pan", equalTo(card.get("pan")));
        assertThat(response.jsonPath().getLong("availableBalance"), equalTo(1000L));
        assertBalance(card, 1000);
    }

    @Test
    void shouldNotCreditAgainWhenRollbackIsRepeated() {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");
        String rrn = reserve(card, 100);
        Map<String, Object> request = rollback(card, rrn, 100);
        given().spec(cards()).body(request).when().post("/api/cards/{pan}/rollback", card.get("pan"))
                .then().statusCode(200);

        Response response = given().spec(cards()).body(request)
                .when().post("/api/cards/{pan}/rollback", card.get("pan"));

        cardError(response, 409, "RollbackAlreadySatisfiedException", containsString("already"));
        assertBalance(card, 1000);
    }

    @Test
    void shouldReturnNotFoundWhenReservationDoesNotExist() {
        Map<String, Object> card = TestData.card();
        String rrn = TestData.rrn();

        Response response = given().spec(cards()).body(rollback(card, rrn, 1))
                .when().post("/api/cards/{pan}/rollback", card.get("pan"));

        cardError(response, 404, "ReservationNotFoundException",
                allOf(containsString("reservation"), containsString(rrn)));
    }

    @Test
    void shouldReturnNotFoundWhenRollingBackMissingCard() {
        String pan = TestData.pan();

        Response response = given().spec(cards()).body(Map.of("pan", pan, "amount", 1, "rrn", TestData.rrn()))
                .when().post("/api/cards/{pan}/rollback", pan);

        cardError(response, 404, "CardNotFoundException", containsString("not found"));
    }

    @ParameterizedTest
    @MethodSource("invalidRollbackFields")
    void shouldRejectInvalidRollbackField(String field, Object value, Matcher<?> message) {
        Map<String, Object> card = TestData.card();
        Map<String, Object> body = rollback(card, TestData.rrn(), 1);
        body.put(field, value);

        Response response = given().spec(cards()).body(body)
                .when().post("/api/cards/{pan}/rollback", card.get("pan"));

        cardError(response, 400, "MethodArgumentNotValidException", message);
    }

    @Test
    void shouldFilterAndPaginateOnlyOwnCards() {
        String bin = createBin();
        createCard(bin);
        createCard(bin);

        Response response = given().spec(cards()).queryParam("bin", bin)
                .queryParam("limit", 1).queryParam("offset", 1).when().get("/api/cards");

        response.then().statusCode(200).body("total", equalTo(2)).body("cards", hasSize(1))
                .body("cards.bin", hasItem(bin));
    }

    @ParameterizedTest
    @ValueSource(strings = {"status", "issuerId", "startDate", "endDate"})
    void shouldApplyEachCardFilter(String filter) {
        String bin = createBin();
        Map<String, Object> card = createCard(bin);
        Instant createdAt = Instant.parse(card.get("createdAt").toString());
        Map<String, Object> filters = Map.of("status", "ACTIVE", "issuerId", "API001",
                "startDate", createdAt.minusSeconds(1).toString(), "endDate", createdAt.plusSeconds(1).toString());

        Response response = given().spec(cards()).queryParam("bin", bin).queryParam(filter, filters.get(filter))
                .when().get("/api/cards");

        response.then().statusCode(200).body("total", equalTo(1)).body("cards", hasSize(1))
                .body("cards[0].pan", equalTo(card.get("pan")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"status", "issuerId", "startDate", "endDate"})
    void shouldExcludeCardWhenFilterDoesNotMatch(String filter) {
        String bin = createBin();
        Map<String, Object> card = createCard(bin);
        Instant createdAt = Instant.parse(card.get("createdAt").toString());
        Map<String, Object> filters = Map.of("status", "BLOCKED", "issuerId", "OTHER01",
                "startDate", createdAt.plusSeconds(1).toString(), "endDate", createdAt.minusSeconds(1).toString());

        Response response = given().spec(cards()).queryParam("bin", bin).queryParam(filter, filters.get(filter))
                .when().get("/api/cards");

        response.then().statusCode(200).body("total", equalTo(0)).body("cards", empty());
    }

    @Test
    void shouldReturnEmptyPageWhenOffsetExceedsOwnSelection() {
        String bin = createBin();
        createCard(bin);

        Response response = given().spec(cards()).queryParam("bin", bin).queryParam("offset", 1)
                .when().get("/api/cards");

        response.then().statusCode(200).body("total", equalTo(1)).body("cards", empty());
    }

    @Test
    void shouldReturnEmptySelectionForUnknownBin() {
        String bin = createBin();

        Response response = given().spec(cards()).queryParam("bin", bin).when().get("/api/cards");

        response.then().statusCode(200).body("total", equalTo(0)).body("cards", empty());
    }

    @ParameterizedTest
    @MethodSource("invalidCardQueryParameters")
    void shouldRejectInvalidCardQueryParameter(String parameter, Object value, String message) {
        Response response = given().spec(cards()).queryParam(parameter, value).when().get("/api/cards");

        cardError(response, 400, "ConstraintViolationException", containsString(message));
    }

    @Test
    void shouldRejectPageLimitAboveServiceMaximum() {
        Response response = given().spec(cards()).queryParam("limit", 10001).when().get("/api/cards");

        cardError(response, 413, "TooLargeLimitException", containsString("10000"));
    }

    @Test
    void shouldAcceptMaximumPageLimit() {
        String bin = createBin();
        createCard(bin);

        Response response = given().spec(cards()).queryParam("bin", bin).queryParam("limit", 10000)
                .when().get("/api/cards");

        response.then().statusCode(200).body("cards", hasSize(1)).body("total", equalTo(1));
    }

    @Test
    void shouldGenerateRequestedNumberOfCards() {
        Map<String, Object> body = Map.of("count", 2, "bins", List.of("400000", "400001"));

        Response response = given().spec(gateway()).body(body).when().post("/api/cards/generate");

        response.then().statusCode(201).body("generated", equalTo(2)).body("cards", hasSize(2))
                .body("cards.bin", hasItem("400000")).body("cards.bin", hasItem("400001"))
                .body("cards[0].pan", matchesPattern("[0-9]{16}"));
    }

    @Test
    void shouldReturnNotFoundWhenGeneratingCardsForUnknownBin() {
        String bin = unusedBin();
        Map<String, Object> body = Map.of("count", 1, "bins", List.of(bin));

        Response response = given().spec(cards()).body(body).when().post("/api/cards/generate");

        cardError(response, 404, "BinNotFoundException", containsString("Unknown BIN: " + bin));
    }

    @ParameterizedTest
    @MethodSource("invalidGenerationFields")
    void shouldRejectInvalidGenerationField(String field, Object value, Matcher<?> message) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("count", 2, "bins", List.of("400000")));
        body.put(field, value);

        Response response = given().spec(cards()).body(body).when().post("/api/cards/generate");

        cardError(response, 400, "MethodArgumentNotValidException", message);
    }

    @Test
    void shouldRejectGenerationCountAboveMaximum() {
        Response response = given().spec(cards()).body(Map.of("count", 10001, "bins", List.of("400000")))
                .when().post("/api/cards/generate");

        cardError(response, 400, "CardGenerationLimitException", containsString("10000"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"pans", "bins"})
    void shouldBulkUpdateSelectedCards(String selection) {
        String bin = createBin();
        Map<String, Object> card = createCard(bin);
        Map<String, Object> body = Map.of(selection,
                List.of(Map.of("pans", card.get("pan"), "bins", bin).get(selection)), "status", "BLOCKED");

        Response response = given().spec(gateway()).body(body).when().post("/api/cards/bulk-update");

        response.then().statusCode(200).body("updated", equalTo(1));
        given().spec(cards()).when().get("/api/cards/{pan}", card.get("pan"))
                .then().statusCode(200).body("status", equalTo("BLOCKED"));
    }

    @Test
    void shouldRejectBulkUpdateWithoutSelection() {
        Response response = given().spec(cards()).body(Map.of("status", "BLOCKED"))
                .when().post("/api/cards/bulk-update");

        cardError(response, 400, "IllegalArgumentException", containsString("Either bin or pans"));
    }

    @Test
    void shouldRejectBulkUpdateWithBothSelections() {
        Map<String, Object> body = Map.of("bins", List.of("400000"), "pans", List.of(TestData.pan()), "status", "BLOCKED");

        Response response = given().spec(cards()).body(body).when().post("/api/cards/bulk-update");

        cardError(response, 400, "IllegalArgumentException", containsString("Only one"));
    }

    @ParameterizedTest
    @MethodSource("invalidBulkFields")
    void shouldRejectInvalidBulkField(String field, Object value, Matcher<?> message) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("pans", List.of(TestData.pan()), "status", "BLOCKED"));
        body.put(field, value);

        Response response = given().spec(cards()).body(body).when().post("/api/cards/bulk-update");

        cardError(response, 400, "MethodArgumentNotValidException", message);
    }

    @Test
    void shouldReturnEmptyBulkUpdateForEmptySelection() {
        Response response = given().spec(cards()).body(Map.of("pans", List.of(), "status", "BLOCKED"))
                .when().post("/api/cards/bulk-update");

        response.then().statusCode(200).body("updated", equalTo(0));
    }

    @Test
    void shouldReadAndDeleteOwnBinMapping() {
        String bin = createBin();

        Response response = given().spec(cards()).when().get("/api/bins/{bin}", bin);

        response.then().statusCode(200).body("bin", equalTo(bin)).body("issuerId", equalTo("API001"));
        given().spec(cards()).when().get("/api/bins").then().statusCode(200).body("bin", hasItem(bin));
        given().spec(cards()).when().delete("/api/bins/{bin}", bin).then().statusCode(204).body(equalTo(""));
        cardError(given().spec(cards()).when().get("/api/bins/{bin}", bin),
                404, "BinNotFoundException", containsString("Unknown BIN"));
        cardError(given().spec(cards()).when().delete("/api/bins/{bin}", bin),
                404, "BinNotFoundException", containsString(bin));
    }

    @Test
    void shouldRejectDuplicateBinMapping() {
        String bin = createBin();

        Response response = given().spec(cards()).body(Map.of("bin", bin, "issuerId", "OTHER01"))
                .when().post("/api/bins");

        cardError(response, 409, "BinAlreadyExistException", containsString(bin));
    }

    @ParameterizedTest
    @ValueSource(strings = {"12345", "1234567", "ABCDEF"})
    void shouldRejectInvalidBinMappingKey(String bin) {
        Response response = given().spec(cards()).body(Map.of("bin", bin, "issuerId", "API001"))
                .when().post("/api/bins");

        cardError(response, 400, "MethodArgumentNotValidException", containsString("exactly 6 digits"));
    }

    @Test
    void shouldReturnCardServiceHealth() {
        Response response = given().spec(cards()).when().get("/health");

        response.then().statusCode(200).body("status", equalTo("ok"))
                .body("service", equalTo("card-management")).body("cardsInDatabase", greaterThanOrEqualTo(0));
    }

    @Tag("defect")
    @DisplayName("tz/05: malformed values are a client error, not HTTP 500")
    @ParameterizedTest
    @ValueSource(strings = {"{", "{\"status\":\"UNKNOWN\"}"})
    void shouldRejectMalformedPatchAsClientError(String body) {
        Map<String, Object> card = TestData.card();

        Response response = given().spec(cards()).body(body)
                .when().patch("/api/cards/{pan}", card.get("pan"));

        response.then().statusCode(400).body("serviceName", equalTo("card-management"));
    }

    @Tag("defect")
    @DisplayName("tz/05: reserve amount is required")
    @Test
    void shouldRejectMissingReservationAmountBeforeBusinessLogic() {
        Map<String, Object> card = TestData.card();

        Response response = given().spec(cards()).body(Map.of("rrn", TestData.rrn()))
                .when().post("/api/cards/{pan}/reserve", card.get("pan"));

        response.then().statusCode(400).body("message", containsString("amount"));
    }

    @Tag("defect")
    @DisplayName("tz/04 reversal: refund cannot exceed reserved amount")
    @Test
    void shouldRejectRollbackAboveReservedAmount() {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");
        String rrn = reserve(card, 10);

        Response response = given().spec(cards()).body(rollback(card, rrn, 11))
                .when().post("/api/cards/{pan}/rollback", card.get("pan"));

        response.then().statusCode(400).body("serviceName", equalTo("card-management"));
        assertBalance(card, 990);
    }

    @Tag("defect")
    @DisplayName("CreateBinIssuerRequest: issuerId must contain 6-10 uppercase letters/digits")
    @ParameterizedTest
    @ValueSource(strings = {"short", "LOW", "bad-id"})
    void shouldValidateIssuerIdWhenCreatingMapping(String issuerId) {
        String bin = unusedBin();

        Response response = given().spec(cards()).body(Map.of("bin", bin, "issuerId", issuerId))
                .when().post("/api/bins");

        response.then().statusCode(400).body("message", containsString("IssuerId"));
    }

    @Tag("defect")
    @DisplayName("practice-5 validation: error body must identify the invalid field")
    @Test
    void shouldNameInvalidCardFieldInValidationError() {
        Map<String, Object> body = cardRequest("400000");
        body.put("dailyLimit", -1);

        Response response = given().spec(cards()).body(body).when().post("/api/cards");

        response.then().statusCode(400).body("message", containsString("dailyLimit"));
    }

    private static Map<String, Object> cardRequest(String bin) {
        return new LinkedHashMap<>(Map.of("bin", bin, "cardholderName", "IVAN IVANOV", "currencyCode", "643",
                "dailyLimit", 10000, "monthlyLimit", 100000, "initialBalance", 1000));
    }

    private Map<String, Object> createCard(String bin) {
        return given().spec(cards()).body(cardRequest(bin)).when().post("/api/cards")
                .then().statusCode(201).extract().jsonPath().getMap("$");
    }

    private String createBin() {
        String bin = unusedBin();
        given().spec(cards()).body(Map.of("bin", bin, "issuerId", "API001")).when().post("/api/bins")
                .then().statusCode(201).body("bin", equalTo(bin)).body("issuerId", equalTo("API001"));
        return bin;
    }

    private String unusedBin() {
        for (int attempt = 0; attempt < 20; attempt++) {
            String candidate = Integer.toString(ThreadLocalRandom.current().nextInt(600000, 999999));
            int status = given().spec(cards()).when().get("/api/bins/{bin}", candidate).statusCode();
            if (status == 404) {
                return candidate;
            }
            assertThat(status, equalTo(200));
        }
        throw new IllegalStateException("Could not allocate an unused BIN through API");
    }

    private String reserve(Map<String, Object> card, int amount) {
        String rrn = TestData.rrn();
        given().spec(cards()).body(Map.of("amount", amount, "rrn", rrn))
                .when().post("/api/cards/{pan}/reserve", card.get("pan")).then().statusCode(200);
        return rrn;
    }

    private static Map<String, Object> rollback(Map<String, Object> card, String rrn, int amount) {
        return new LinkedHashMap<>(Map.of("pan", card.get("pan"), "rrn", rrn, "amount", amount));
    }

    private void assertBalance(Map<String, Object> card, long balance) {
        Response response = given().spec(cards()).when().get("/api/cards/{pan}", card.get("pan"));
        response.then().statusCode(200).body("pan", equalTo(card.get("pan")));
        assertThat(response.jsonPath().getLong("availableBalance"), equalTo(balance));
    }

    private static void cardError(Response response, int status, String error, Matcher<?> message) {
        response.then().statusCode(status).contentType("application/json")
                .body("serviceName", equalTo("card-management"))
                .body("error", equalTo(error)).body("message", message).body("timestamp", notNullValue());
    }

    private static Stream<Arguments> invalidCardFields() {
        return Stream.of(
                Arguments.of("bin", null, containsString("must not be blank")),
                Arguments.of("bin", "12345", containsString("exactly 6 digits")),
                Arguments.of("bin", "1234567", containsString("exactly 6 digits")),
                Arguments.of("bin", "ABCDEF", containsString("exactly 6 digits")),
                Arguments.of("cardholderName", null, containsString("must not be blank")),
                Arguments.of("cardholderName", "Ivan Ivanov", containsString("uppercase letters")),
                Arguments.of("cardholderName", "IVAN 1", containsString("uppercase letters")),
                Arguments.of("currencyCode", null, containsString("must not be blank")),
                Arguments.of("currencyCode", "64", containsString("exactly 3")),
                Arguments.of("currencyCode", "6430", containsString("exactly 3")),
                Arguments.of("currencyCode", "RUB", containsString("digits only")),
                Arguments.of("dailyLimit", -1, containsString("can not be negative")),
                Arguments.of("monthlyLimit", -1, containsString("can not be negative"))
        );
    }

    private static Stream<Arguments> invalidPanOperations() {
        Stream<Arguments> mainOperations = Stream.of(Method.GET, Method.PATCH, Method.DELETE)
                .flatMap(method -> Stream.of("123456789012345", "12345678901234567", "AAAAAAAAAAAAAAAA")
                        .map(pan -> Arguments.of(method, "", pan)));
        Stream<Arguments> moneyOperations = Stream.of("/reserve", "/rollback")
                .flatMap(suffix -> Stream.of("123456789012345", "12345678901234567", "AAAAAAAAAAAAAAAA")
                        .map(pan -> Arguments.of(Method.POST, suffix, pan)));
        return Stream.concat(mainOperations, moneyOperations);
    }

    private static Stream<Arguments> patches() {
        return Stream.of(Arguments.of("status", "BLOCKED"), Arguments.of("dailyLimit", 20000),
                Arguments.of("monthlyLimit", 200000), Arguments.of("availableBalance", 0));
    }

    private static Stream<Arguments> invalidReservationFields() {
        return Stream.of(
                Arguments.of("amount", 0, containsString("greater than 0")),
                Arguments.of("amount", -1, containsString("greater than 0")),
                Arguments.of("rrn", null, containsString("must not be blank")),
                Arguments.of("rrn", "12345678901", containsString("exactly 12 digits")),
                Arguments.of("rrn", "1234567890123", containsString("exactly 12 digits")),
                Arguments.of("rrn", "ABCDEFGHIJKL", containsString("exactly 12 digits"))
        );
    }

    private static Stream<Arguments> invalidRollbackFields() {
        return Stream.concat(invalidReservationFields(), Stream.of(
                Arguments.of("amount", null, containsString("must not be null")),
                Arguments.of("pan", null, containsString("must not be blank")),
                Arguments.of("pan", "123456789012345", containsString("exactly 16 digits")),
                Arguments.of("pan", "12345678901234567", containsString("exactly 16 digits")),
                Arguments.of("pan", "AAAAAAAAAAAAAAAA", containsString("exactly 16 digits"))
        ));
    }

    private static Stream<Arguments> invalidCardQueryParameters() {
        return Stream.of(
                Arguments.of("limit", 0, "greater than 0"), Arguments.of("limit", -1, "greater than 0"),
                Arguments.of("offset", -1, "can not be negative"),
                Arguments.of("bin", "12345", "exactly 6 digits"),
                Arguments.of("bin", "1234567", "exactly 6 digits"),
                Arguments.of("bin", "ABCDEF", "exactly 6 digits"),
                Arguments.of("issuerId", "bad-id", "match"),
                Arguments.of("issuerId", "ABCDEFGHIJK", "between 1 and 10")
        );
    }

    private static Stream<Arguments> invalidGenerationFields() {
        return Stream.of(
                Arguments.of("count", 0, containsString("greater than or equal to 1")),
                Arguments.of("count", -1, containsString("greater than or equal to 1")),
                Arguments.of("bins", null, containsString("must not be empty")),
                Arguments.of("bins", List.of(), containsString("must not be empty")),
                Arguments.of("bins", List.of("12345"), containsString("exactly 6 digits")),
                Arguments.of("bins", List.of("1234567"), containsString("exactly 6 digits")),
                Arguments.of("bins", List.of("ABCDEF"), containsString("exactly 6 digits"))
        );
    }

    private static Stream<Arguments> invalidBulkFields() {
        return Stream.of(
                Arguments.of("status", null, containsString("must not be null")),
                Arguments.of("pans", List.of("123456789012345"), containsString("exactly 16 digits")),
                Arguments.of("pans", List.of("12345678901234567"), containsString("exactly 16 digits")),
                Arguments.of("pans", List.of("AAAAAAAAAAAAAAAA"), containsString("exactly 16 digits"))
        );
    }
}
