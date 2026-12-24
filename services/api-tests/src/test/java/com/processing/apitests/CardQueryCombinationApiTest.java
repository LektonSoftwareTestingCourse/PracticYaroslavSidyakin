package com.processing.apitests;

import com.processing.apitests.support.ApiSupport;
import io.restassured.response.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.isIn;

/** CardController/CriteriaBuilder: six presence factors in L8; result order is unspecified. */
class CardQueryCombinationApiTest extends ApiSupport {
    private static final List<String> FACTORS = List.of(
            "status", "issuerId", "startDate", "endDate", "limit", "offset");

    @ParameterizedTest(name = "cards L8 {0}")
    @MethodSource("combinations")
    void shouldCombineCardFiltersAndPagination(String combination, int expectedTotal,
            int expectedPageSize, List<Integer> expectedRows) {
        Fixture fixture = createFixture();
        Map<String, Object> parameters = parameters(combination, fixture);
        List<String> expectedPans = expectedRows.stream()
                .map(index -> fixture.cards().get(index).get("pan").toString()).toList();

        Response response = given()
                .spec(cards())
                .queryParams(parameters)
        .when()
                .get("/api/cards");

        response.then()
                .statusCode(200)
                .body("total", equalTo(expectedTotal))
                .body("cards", hasSize(expectedPageSize))
                .body("cards.bin", everyItem(equalTo(fixture.bin())));
        assertPageComposition(response.jsonPath().getList("cards.pan", String.class), expectedPans,
                expectedPageSize, parameters.containsKey("limit") || parameters.containsKey("offset"));
    }

    static Stream<Arguments> combinations() {
        return Stream.of(
                Arguments.of("000000", 8, 8, List.of(0, 1, 2, 3, 4, 5, 6, 7)),
                Arguments.of("001011", 6, 2, List.of(2, 3, 4, 5, 6, 7)),
                Arguments.of("010101", 3, 2, List.of(0, 3, 4)),
                Arguments.of("011110", 2, 2, List.of(3, 4)),
                Arguments.of("100110", 3, 2, List.of(0, 2, 4)),
                Arguments.of("101101", 2, 1, List.of(2, 4)),
                Arguments.of("110011", 2, 1, List.of(0, 4)),
                Arguments.of("111000", 1, 1, List.of(4))
        );
    }

    private static void assertPageComposition(List<String> actual, List<String> expected,
            int pageSize, boolean paginated) {
        assertThat(actual, everyItem(isIn(expected)));
        assertThat(new HashSet<>(actual), hasSize(pageSize));
        if (!paginated) {
            assertThat(actual, containsInAnyOrder(expected.toArray(String[]::new)));
        }
    }

    private static Map<String, Object> parameters(String combination, Fixture fixture) {
        Map<String, Object> values = Map.of(
                "status", "ACTIVE",
                "issuerId", "API001",
                "startDate", fixture.cards().get(2).get("createdAt"),
                "endDate", fixture.cards().get(5).get("createdAt"),
                "limit", 2,
                "offset", 1
        );
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("bin", fixture.bin());
        for (int factor = 0; factor < FACTORS.size(); factor++) {
            if (combination.charAt(factor) == '1') {
                String name = FACTORS.get(factor);
                query.put(name, values.get(name));
            }
        }
        return query;
    }

    private static Fixture createFixture() {
        String bin = unusedBin();
        List<String> statuses = List.of("ACTIVE", "BLOCKED", "ACTIVE", "BLOCKED",
                "ACTIVE", "BLOCKED", "ACTIVE", "BLOCKED");
        List<String> issuers = List.of("API001", "API002", "API002", "API001",
                "API001", "API002", "API002", "API001");
        List<Map<String, Object>> created = new ArrayList<>();
        String currentIssuer = null;
        for (int row = 0; row < statuses.size(); row++) {
            String issuer = issuers.get(row);
            if (!issuer.equals(currentIssuer)) {
                replaceMapping(bin, issuer, currentIssuer != null);
                currentIssuer = issuer;
            }
            Map<String, Object> card = createCard(bin, statuses.get(row));
            if (!created.isEmpty()) {
                Instant previous = Instant.parse(created.get(created.size() - 1).get("createdAt").toString());
                assertThat("Fixture creation dates must be distinct and increasing",
                        Instant.parse(card.get("createdAt").toString()), greaterThan(previous));
            }
            created.add(card);
        }
        return new Fixture(bin, List.copyOf(created));
    }

    private static Map<String, Object> createCard(String bin, String status) {
        Map<String, Object> request = Map.of("bin", bin, "cardholderName", "API TEST",
                "currencyCode", "643", "dailyLimit", 10000, "monthlyLimit", 100000, "initialBalance", 1000);
        Map<String, Object> created = given().spec(cards()).body(request)
        .when().post("/api/cards")
        .then().statusCode(201).body("bin", equalTo(bin)).extract().jsonPath().getMap("$");
        given().spec(cards()).body(Map.of("status", status))
        .when().patch("/api/cards/{pan}", created.get("pan"))
        .then().statusCode(200).body("status", equalTo(status));
        return given().spec(cards())
        .when().get("/api/cards/{pan}", created.get("pan"))
        .then().statusCode(200).extract().jsonPath().getMap("$");
    }

    private static void replaceMapping(String bin, String issuer, boolean exists) {
        if (exists) {
            given().spec(cards())
            .when().delete("/api/bins/{bin}", bin)
            .then().statusCode(204);
        }
        given().spec(cards()).body(Map.of("bin", bin, "issuerId", issuer))
        .when().post("/api/bins")
        .then().statusCode(201).body("bin", equalTo(bin)).body("issuerId", equalTo(issuer));
    }

    private static String unusedBin() {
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

    private record Fixture(String bin, List<Map<String, Object>> cards) {
    }
}
