package com.processing.apitests;

import com.processing.apitests.support.ApiSupport;
import com.processing.apitests.support.TestData;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/** L16 presence/absence combinations: seven filters, limit and offset; PAN isolates each fixture. */
class QueryCombinationApiTest extends ApiSupport {

    @ParameterizedTest(name = "query combination {0}")
    @MethodSource("combinations")
    void shouldCombineFiltersWhenQueryParametersAreSelected(
            String combination, Map<String, Object> parameters, int expectedTotal, List<Integer> expectedRows) {
        String pan = TestData.pan();
        String merchant = "API" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        List<Map<String, Object>> rows = seedTransactions(pan, merchant);
        Map<String, Object> query = new LinkedHashMap<>(parameters);
        query.replace("merchantId", merchant);
        List<String> expectedIds = expectedRows.stream().map(index -> rows.get(index).get("id").toString()).toList();

        given()
                .spec(gateway())
                .queryParam("pan", pan)
                .queryParams(query)
        .when()
                .get("/api/transactions/search")
        .then()
                .statusCode(200)
                .body("total", equalTo(expectedTotal))
                .body("transactions", hasSize(expectedRows.size()))
                .body("transactions.id", equalTo(expectedIds));
    }

    static Stream<Arguments> combinations() {
        return Stream.of(
                Arguments.of("000000000", Map.of(), 8, List.of(7, 6, 5, 4, 3, 2, 1, 0)),
                Arguments.of("101010101", Map.of("status", "DECLINED", "mcc", "5411",
                        "declineReason", "INSUFFICIENT_FUNDS", "dateTo", "2024-02-03", "offset", 1), 1, List.of()),
                Arguments.of("011001100", Map.of("issuerId", "ISS001", "mcc", "5411",
                        "dateFrom", "2024-02-02", "dateTo", "2024-02-03"), 1, List.of(4)),
                Arguments.of("110011001", Map.of("status", "DECLINED", "issuerId", "ISS001",
                        "declineReason", "INSUFFICIENT_FUNDS", "dateFrom", "2024-02-02", "offset", 1), 2, List.of(3)),
                Arguments.of("000111100", Map.of("merchantId", "OWN", "declineReason", "INSUFFICIENT_FUNDS",
                        "dateFrom", "2024-02-02", "dateTo", "2024-02-03"), 1, List.of(2)),
                Arguments.of("101101001", Map.of("status", "DECLINED", "mcc", "5411",
                        "merchantId", "OWN", "dateFrom", "2024-02-02", "offset", 1), 1, List.of()),
                Arguments.of("011110000", Map.of("issuerId", "ISS001", "mcc", "5411",
                        "merchantId", "OWN", "declineReason", "INSUFFICIENT_FUNDS"), 0, List.of()),
                Arguments.of("110100101", Map.of("status", "DECLINED", "issuerId", "ISS001",
                        "merchantId", "OWN", "dateTo", "2024-02-03", "offset", 1), 1, List.of()),
                Arguments.of("000000011", Map.of("limit", 2, "offset", 1), 8, List.of(6, 5)),
                Arguments.of("101010110", Map.of("status", "DECLINED", "mcc", "5411",
                        "declineReason", "INSUFFICIENT_FUNDS", "dateTo", "2024-02-03", "limit", 2), 1, List.of(2)),
                Arguments.of("011001111", Map.of("issuerId", "ISS001", "mcc", "5411",
                        "dateFrom", "2024-02-02", "dateTo", "2024-02-03", "limit", 2, "offset", 1), 1, List.of()),
                Arguments.of("110011010", Map.of("status", "DECLINED", "issuerId", "ISS001",
                        "declineReason", "INSUFFICIENT_FUNDS", "dateFrom", "2024-02-02",
                        "limit", 2), 2, List.of(6, 3)),
                Arguments.of("000111111", Map.of("merchantId", "OWN", "declineReason", "INSUFFICIENT_FUNDS",
                        "dateFrom", "2024-02-02", "dateTo", "2024-02-03", "limit", 2, "offset", 1), 1, List.of()),
                Arguments.of("101101010", Map.of("status", "DECLINED", "mcc", "5411",
                        "merchantId", "OWN", "dateFrom", "2024-02-02", "limit", 2), 1, List.of(2)),
                Arguments.of("011110011", Map.of("issuerId", "ISS001", "mcc", "5411",
                        "merchantId", "OWN", "declineReason", "INSUFFICIENT_FUNDS",
                        "limit", 2, "offset", 1), 0, List.of()),
                Arguments.of("110100110", Map.of("status", "DECLINED", "issuerId", "ISS001",
                        "merchantId", "OWN", "dateTo", "2024-02-03", "limit", 2), 1, List.of(0))
        );
    }

    private static List<Map<String, Object>> seedTransactions(String pan, String merchant) {
        String otherMerchant = "API" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        List<Map<String, Object>> rows = List.of(
                transaction(pan, merchant, "DECLINED", "ISS001", "5411", "CARD_NOT_FOUND", "2024-02-01T12:00:00Z"),
                transaction(pan, otherMerchant, "APPROVED", "ISS002", "5812", null, "2024-02-01T12:00:01Z"),
                transaction(pan, merchant, "DECLINED", "ISS002", "5411", "INSUFFICIENT_FUNDS", "2024-02-02T12:00:00Z"),
                transaction(pan, otherMerchant, "DECLINED", "ISS001", "5812",
                        "INSUFFICIENT_FUNDS", "2024-02-02T12:00:01Z"),
                transaction(pan, merchant, "APPROVED", "ISS001", "5411", null, "2024-02-03T12:00:00Z"),
                transaction(pan, otherMerchant, "DECLINED", "ISS002", "5812", "CARD_NOT_FOUND", "2024-02-03T12:00:01Z"),
                transaction(pan, otherMerchant, "DECLINED", "ISS001", "5411",
                        "INSUFFICIENT_FUNDS", "2024-02-04T12:00:00Z"),
                transaction(pan, merchant, "DECLINED", "ISS002", "5812", "INSUFFICIENT_FUNDS", "2024-02-04T12:00:01Z")
        );
        rows.forEach(ApiSupport::store);
        return rows;
    }

    private static Map<String, Object> transaction(String pan, String merchant, String status, String issuer,
            String mcc, String reason, String timestamp) {
        Map<String, Object> transaction = TestData.logTransaction();
        transaction.put("pan", pan);
        transaction.put("merchantId", merchant);
        transaction.put("status", status);
        transaction.put("issuerId", issuer);
        transaction.put("mcc", mcc);
        transaction.put("declineReason", reason);
        transaction.put("createdAt", timestamp);
        transaction.put("transmissionDateTime", timestamp);
        return transaction;
    }
}
