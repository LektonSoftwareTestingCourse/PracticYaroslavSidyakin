package com.processing.apitests;

import com.processing.apitests.support.ApiSupport;
import com.processing.apitests.support.TestData;
import io.restassured.response.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/** Sources: AuthControllerImpl, AuthorizationRequest, RollbackRequest and tz/04-authorization.md. */
class AuthorizationApiTest extends ApiSupport {

    @Test
    void shouldApproveValidAuthorization() {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");
        Map<String, Object> request = TestData.authorization(card);
        request.put("amount", 100);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        approved(response, request);
        assertBalance(card, 900);
    }

    @ParameterizedTest
    @ValueSource(longs = {999, 1000})
    void shouldApproveAmountsBelowAndAtAvailableBalance(long amount) {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");
        Map<String, Object> request = TestData.authorization(card);
        request.put("amount", amount);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        approved(response, request);
        assertBalance(card, 1000 - amount);
    }

    @ParameterizedTest
    @CsvSource({"INACTIVE, 05, CARD_INACTIVE", "BLOCKED, 05, CARD_BLOCKED", "EXPIRED, 54, CARD_EXPIRED"})
    void shouldReturnSpecificDeclineForCardStatus(String status, String code, String reason) {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, status);
        Map<String, Object> request = TestData.authorization(card);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        declined(response, 403, code, reason, request);
        assertBalance(card, 1000);
    }

    @ParameterizedTest
    @CsvSource({
            "BLOCKED, 1000, 10000, 100000, 100, 05, CARD_BLOCKED",
            "INACTIVE, 1000, 10000, 100000, 100, 05, CARD_INACTIVE",
            "EXPIRED, 1000, 10000, 100000, 100, 54, CARD_EXPIRED",
            "ACTIVE, 0, 10000, 100000, 1, 51, INSUFFICIENT_FUNDS",
            "ACTIVE, 1000, 10, 100000, 11, 61, EXCEEDS_AMOUNT_LIMIT"
    })
    void shouldPreserveBusinessDeclineThroughGateway(String status, long balance, long daily, long monthly,
            long amount, String code, String reason) {
        Map<String, Object> card = TestData.card(balance, daily, monthly, status);
        Map<String, Object> request = TestData.transaction(card);
        request.put("amount", amount);

        Response response = given().spec(gateway()).body(request).when().post("/api/transactions");

        declined(response, 200, code, reason, request);
        assertBalance(card, balance);
    }

    @Test
    void shouldReturnExpiredCardForRequestAfterExpiryMonth() {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");
        Map<String, Object> request = TestData.authorization(card);
        request.put("transmissionDateTime", expiry(card).plusMonths(1).atDay(1)
                .atStartOfDay().toInstant(ZoneOffset.UTC).toString());

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        declined(response, 403, "54", "CARD_EXPIRED", request);
        assertBalance(card, 1000);
    }

    @Test
    void shouldApproveOnLastDayOfExpiryMonth() {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");
        Map<String, Object> request = TestData.authorization(card);
        request.put("amount", 1);
        request.put("transmissionDateTime", expiry(card).atEndOfMonth()
                .atTime(23, 59, 59).toInstant(ZoneOffset.UTC).toString());

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        approved(response, request);
        assertBalance(card, 999);
    }

    @Test
    void shouldKeepBlockedReasonWhenCardIsAlsoPastExpiryDate() {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "BLOCKED");
        Map<String, Object> request = TestData.authorization(card);
        request.put("transmissionDateTime", expiry(card).plusMonths(1).atDay(1)
                .atStartOfDay().toInstant(ZoneOffset.UTC).toString());

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        declined(response, 403, "05", "CARD_BLOCKED", request);
    }

    @Test
    void shouldReturnCardNotFoundWhenPanDoesNotExist() {
        Map<String, Object> request = TestData.authorization(TestData.card());
        request.put("pan", TestData.pan());

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        declined(response, 404, "14", "CARD_NOT_FOUND", request);
    }

    @Test
    void shouldReturnCardNotFoundWhenCardWasDeleted() {
        Map<String, Object> card = TestData.card();
        Map<String, Object> request = TestData.authorization(card);
        given().spec(cards()).when().delete("/api/cards/{pan}", card.get("pan")).then().statusCode(204);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        declined(response, 404, "14", "CARD_NOT_FOUND", request);
    }

    @Test
    void shouldReturnInvalidCardWhenSwitchCannotRouteBin() {
        Map<String, Object> request = TestData.transaction(TestData.card());
        request.put("pan", "999999" + TestData.pan().substring(6));

        Response response = given().spec(switchService()).body(request).when().post("/api/internal/route");

        declined(response, 200, "14", "CARD_NOT_FOUND", request);
    }

    @ParameterizedTest
    @CsvSource({"1000, 1001", "0, 1"})
    void shouldReturnInsufficientFundsWhenAmountExceedsBalance(long balance, long amount) {
        Map<String, Object> card = TestData.card(balance, 10000, 100000, "ACTIVE");
        Map<String, Object> request = TestData.authorization(card);
        request.put("amount", amount);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        declined(response, 422, "51", "INSUFFICIENT_FUNDS", request);
        assertBalance(card, balance);
    }

    @Test
    void shouldApproveAtDailyLimit() {
        Map<String, Object> card = TestData.card(10000, 1000, 10000, "ACTIVE");
        Map<String, Object> request = TestData.authorization(card);
        request.put("amount", 1000);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        approved(response, request);
        assertBalance(card, 9000);
    }

    @Test
    void shouldDeclineWhenSingleAmountExceedsDailyLimit() {
        Map<String, Object> card = TestData.card(10000, 1000, 10000, "ACTIVE");
        Map<String, Object> request = TestData.authorization(card);
        request.put("amount", 1001);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        declined(response, 400, "61", "EXCEEDS_AMOUNT_LIMIT", request);
        assertBalance(card, 10000);
    }

    @Test
    void shouldDeclineWhenEarlierOperationsExhaustDailyLimit() {
        Map<String, Object> card = TestData.card(10000, 100, 10000, "ACTIVE");
        Map<String, Object> first = TestData.authorization(card);
        first.put("amount", 100);
        given().spec(authorization()).body(first).when().post("/api/internal/authorize").then().statusCode(200);
        Map<String, Object> request = TestData.authorization(card);
        request.put("amount", 1);
        request.put("transmissionDateTime", first.get("transmissionDateTime"));

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        declined(response, 400, "61", "EXCEEDS_AMOUNT_LIMIT", request);
        assertBalance(card, 9900);
    }

    @ParameterizedTest
    @CsvSource({"50, 200, 00, APPROVED, , 9850", "51, 400, 61, DECLINED, EXCEEDS_AMOUNT_LIMIT, 9900"})
    void shouldApplyMonthlyLimitAcrossDifferentDays(long amount, int httpStatus, String code, String status,
            String reason, long balance) {
        Map<String, Object> card = TestData.card(10000, 100, 150, "ACTIVE");
        LocalDate monthStart = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1);
        Map<String, Object> first = TestData.authorization(card);
        first.put("amount", 100);
        first.put("transmissionDateTime", monthStart.atTime(12, 0).toInstant(ZoneOffset.UTC).toString());
        given().spec(authorization()).body(first).when().post("/api/internal/authorize").then().statusCode(200);
        Map<String, Object> request = TestData.authorization(card);
        request.put("amount", amount);
        request.put("transmissionDateTime", monthStart.plusDays(1).atTime(12, 0).toInstant(ZoneOffset.UTC).toString());

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        response.then().statusCode(httpStatus).body("status", equalTo(status)).body("responseCode", equalTo(code))
                .body("stan", equalTo(request.get("stan"))).body("declineReason", equalTo(reason));
        assertBalance(card, balance);
    }

    @ParameterizedTest
    @MethodSource("invalidAuthorizationFields")
    void shouldRejectAuthorizationFieldViolatingDtoRule(String field, Object value) {
        Map<String, Object> request = TestData.authorization(TestData.card());
        request.put(field, value);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        response.then().statusCode(400).contentType("application/json")
                .body("error", equalTo("Bad Request"))
                .body("path", equalTo("/api/internal/authorize")).body("timestamp", notNullValue());
    }

    @Test
    void shouldRollbackAuthorizedReservation() {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");
        String rrn = authorize(card, 100);
        Map<String, Object> request = rollback(card, rrn, 100);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/rollback");

        response.then().statusCode(200).body("status", equalTo("APPROVED")).body("responseCode", equalTo("00"))
                .body("rrn", equalTo(rrn)).body("declineReason", nullValue());
        assertBalance(card, 1000);
    }

    @Test
    void shouldReturnTransactionNotFoundWhenRollbackRrnIsUnknown() {
        Map<String, Object> card = TestData.card();
        String rrn = TestData.rrn();

        Response response = given().spec(authorization()).body(rollback(card, rrn, 1))
                .when().post("/api/internal/rollback");

        response.then().statusCode(404).body("status", equalTo("DECLINED")).body("responseCode", equalTo("14"))
                .body("declineReason", equalTo("TRANSACTION_NOT_FOUND")).body("rrn", equalTo(rrn));
    }

    @Test
    void shouldReturnConflictWithoutCreditingTwiceWhenRollbackIsRepeated() {
        Map<String, Object> card = TestData.card(1000, 10000, 100000, "ACTIVE");
        String rrn = authorize(card, 100);
        Map<String, Object> request = rollback(card, rrn, 100);
        given().spec(authorization()).body(request).when().post("/api/internal/rollback").then().statusCode(200);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/rollback");

        response.then().statusCode(409).body("status", equalTo("DECLINED")).body("responseCode", equalTo("05"))
                .body("declineReason", equalTo("ALREADY_ROLLED_BACK")).body("rrn", equalTo(rrn));
        assertBalance(card, 1000);
    }

    @ParameterizedTest
    @MethodSource("invalidRollbackFields")
    void shouldRejectInvalidInternalRollbackField(String field, Object value) {
        Map<String, Object> request = rollback(TestData.card(), TestData.rrn(), 1);
        request.put(field, value);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/rollback");

        response.then().statusCode(400).body("error", equalTo("Bad Request"))
                .body("path", equalTo("/api/internal/rollback")).body("timestamp", notNullValue());
    }

    @Test
    void shouldReturnHealthyAuthorizationAndCardDependency() {
        Response response = given().spec(authorization()).when().get("/health");

        response.then().statusCode(200).body("status", equalTo("ok"))
                .body("service", equalTo("authorization")).body("dependencies.card-management", equalTo("ok"));
    }

    @Tag("defect")
    @DisplayName("OpenAPI AuthorizationRequest: numeric fields must contain digits, terminalType is an enum")
    @ParameterizedTest
    @CsvSource({"mti, ABCD", "stan, ABCDEF", "pan, AAAAAAAAAAAAAAAA", "processingCode, ABCDEF",
            "currencyCode, RUB", "mcc, SHOP", "terminalType, MOBILE"})
    void shouldRejectFormatsDeclaredByOpenApi(String field, String value) {
        Map<String, Object> request = TestData.authorization(TestData.card());
        request.put(field, value);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        response.then().statusCode(400).body("error", equalTo("Bad Request"));
    }

    @Tag("defect")
    @DisplayName("OpenAPI amount: positive integer; zero must not become CARD_NOT_FOUND")
    @ParameterizedTest
    @ValueSource(doubles = {0, 0.5})
    void shouldRejectInvalidAmountBeforeReservation(double amount) {
        Map<String, Object> request = TestData.authorization(TestData.card());
        request.put("amount", amount);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        response.then().statusCode(400).body("error", equalTo("Bad Request"));
    }

    @Tag("defect")
    @DisplayName("OpenAPI AuthorizationResponse: response MTI is 0110")
    @Test
    void shouldReturnResponseMtiForApprovedAuthorization() {
        Map<String, Object> request = TestData.authorization(TestData.card());

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        response.then().statusCode(200).body("mti", equalTo("0110"));
    }

    @Tag("defect")
    @DisplayName("tz/04 algorithm: limits are checked before available balance")
    @Test
    void shouldReturnLimitReasonWhenBothBalanceAndLimitAreExceeded() {
        Map<String, Object> card = TestData.card(100, 50, 1000, "ACTIVE");
        Map<String, Object> request = TestData.authorization(card);
        request.put("amount", 101);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        response.then().body("status", equalTo("DECLINED")).body("responseCode", equalTo("61"))
                .body("declineReason", equalTo("EXCEEDS_AMOUNT_LIMIT"));
    }

    @Tag("defect")
    @DisplayName("tz/04 reversal: rollback releases used limit")
    @Test
    void shouldReleaseLimitAfterSuccessfulRollback() {
        Map<String, Object> card = TestData.card(1000, 10, 100, "ACTIVE");
        String rrn = authorize(card, 10);
        given().spec(authorization()).body(rollback(card, rrn, 10))
                .when().post("/api/internal/rollback").then().statusCode(200);
        Map<String, Object> request = TestData.authorization(card);
        request.put("amount", 10);

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        approved(response, request);
    }

    @Tag("defect")
    @DisplayName("practice-5 validation: error body identifies invalid field and rule")
    @Test
    void shouldDescribeInvalidAuthorizationField() {
        Map<String, Object> request = TestData.authorization(TestData.card());
        request.put("stan", "12345");

        Response response = given().spec(authorization()).body(request).when().post("/api/internal/authorize");

        response.then().statusCode(400).body("message", containsString("stan"));
    }

    private String authorize(Map<String, Object> card, int amount) {
        Map<String, Object> body = TestData.authorization(card);
        body.put("amount", amount);
        return given().spec(authorization()).body(body).when().post("/api/internal/authorize")
                .then().statusCode(200).body("status", equalTo("APPROVED"))
                .extract().path("rrn");
    }

    private void assertBalance(Map<String, Object> card, long balance) {
        Response response = given().spec(cards()).when().get("/api/cards/{pan}", card.get("pan"));
        response.then().statusCode(200).body("pan", equalTo(card.get("pan")));
        assertThat(response.jsonPath().getLong("availableBalance"), equalTo(balance));
    }

    private static void approved(Response response, Map<String, Object> request) {
        response.then().statusCode(200).contentType("application/json")
                .body("status", equalTo("APPROVED")).body("responseCode", equalTo("00"))
                .body("stan", equalTo(request.get("stan")))
                .body("rrn", matchesPattern("[0-9]{12}")).body("authCode", matchesPattern("[A-Z0-9]{6}"))
                .body("declineReason", nullValue()).body("processingTimeMs", greaterThanOrEqualTo(0));
    }

    private static void declined(Response response, int status, String code, String reason, Map<String, Object> request) {
        response.then().statusCode(status).contentType("application/json")
                .body("status", equalTo("DECLINED")).body("responseCode", equalTo(code))
                .body("declineReason", equalTo(reason)).body("stan", equalTo(request.get("stan")))
                .body("rrn", nullValue()).body("authCode", nullValue());
    }

    private static YearMonth expiry(Map<String, Object> card) {
        return YearMonth.parse(card.get("expiryDate").toString());
    }

    private static Map<String, Object> rollback(Map<String, Object> card, String rrn, int amount) {
        return new LinkedHashMap<>(Map.of("pan", card.get("pan"), "rrn", rrn, "amount", amount));
    }

    private static Stream<Arguments> invalidAuthorizationFields() {
        Stream<Arguments> required = List.of("mti", "stan", "pan", "processingCode", "currencyCode",
                        "terminalId", "merchantId", "mcc", "acquirerId", "issuerId").stream()
                .flatMap(field -> Stream.of(Arguments.of(field, null), Arguments.of(field, " ")));
        Stream<Arguments> lengths = Map.of("mti", 4, "stan", 6, "pan", 16, "processingCode", 6,
                        "currencyCode", 3, "terminalId", 8, "merchantId", 15, "mcc", 4).entrySet().stream()
                .flatMap(entry -> Stream.of(Arguments.of(entry.getKey(), "1".repeat(entry.getValue() - 1)),
                        Arguments.of(entry.getKey(), "1".repeat(entry.getValue() + 1))));
        return Stream.concat(Stream.concat(required, lengths), Stream.of(
                Arguments.of("amount", null), Arguments.of("amount", -1),
                Arguments.of("transmissionDateTime", null)));
    }

    private static Stream<Arguments> invalidRollbackFields() {
        return Stream.of(
                Arguments.of("rrn", null), Arguments.of("rrn", " "),
                Arguments.of("rrn", "12345678901"), Arguments.of("rrn", "1234567890123"),
                Arguments.of("rrn", "ABCDEFGHIJKL"),
                Arguments.of("pan", null), Arguments.of("pan", " "),
                Arguments.of("pan", "123456789012345"), Arguments.of("pan", "12345678901234567"),
                Arguments.of("pan", "AAAAAAAAAAAAAAAA"),
                Arguments.of("amount", null), Arguments.of("amount", 0), Arguments.of("amount", -1)
        );
    }
}
