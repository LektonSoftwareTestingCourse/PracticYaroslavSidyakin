package com.processing.apitests;

import com.processing.apitests.support.ApiSupport;
import com.processing.apitests.support.TestData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.isEmptyString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;

/** Contracts: Switch RouteController/RouteService; BinLookupController; TC-P3-03/06/07. */
class RoutingApiTest extends ApiSupport {

    @Test
    void shouldApproveWhenDirectSwitchRequestHasKnownBin() {
        Map<String, Object> request = TestData.transaction(TestData.card());

        given()
                .spec(switchService())
                .body(request)
        .when()
                .post("/api/internal/route")
        .then()
                .statusCode(200)
                .body("stan", equalTo(request.get("stan")))
                .body("status", equalTo("APPROVED"))
                .body("responseCode", equalTo("00"))
                .body("rrn", matchesPattern("[0-9]{12}"))
                .body("authCode", matchesPattern("[A-Z0-9]{6}"))
                .body("declineReason", nullValue())
                .body("processingTimeMs", greaterThanOrEqualTo(0));
    }

    @Test
    void shouldDeclineInvalidCardWhenSwitchCannotResolveBin() {
        Map<String, Object> request = TestData.transaction(TestData.card());
        request.put("pan", "999999" + TestData.pan().substring(6));

        given()
                .spec(switchService())
                .body(request)
        .when()
                .post("/api/internal/route")
        .then()
                .statusCode(200)
                .body("stan", equalTo(request.get("stan")))
                .body("status", equalTo("DECLINED"))
                .body("responseCode", equalTo("14"))
                .body("declineReason", equalTo("CARD_NOT_FOUND"))
                .body("rrn", nullValue())
                .body("authCode", nullValue());
    }

    @Test
    void shouldRejectMalformedJsonWhenCallingSwitchDirectly() {
        given()
                .spec(switchService())
                .body("{")
        .when()
                .post("/api/internal/route")
        .then()
                .statusCode(400)
                .body("status", equalTo(400))
                .body("error", equalTo("Bad Request"));
    }

    @ParameterizedTest
    @CsvSource({"400000, ISS001, Test Bank 1", "400001, ISS002, Test Bank 2", "400002, ISS003, Test Bank 3",
            "400003, ISS004, Test Bank 4", "400004, ISS005, Test Bank 5"})
    void shouldResolveIssuerWhenBinExists(String bin, String issuerId, String issuerName) {
        given()
                .spec(binLookup())
                .pathParam("bin", bin)
        .when()
                .get("/api/bin/{bin}")
        .then()
                .statusCode(200)
                .body("bin", equalTo(bin))
                .body("issuerId", equalTo(issuerId))
                .body("issuerName", equalTo(issuerName));
    }

    @ParameterizedTest
    @ValueSource(strings = {"999999", "40000", "ABCDEF"})
    void shouldReturnNotFoundWhenBinHasNoMapping(String bin) {
        given()
                .spec(binLookup())
                .pathParam("bin", bin)
        .when()
                .get("/api/bin/{bin}")
        .then()
                .statusCode(404)
                .body(isEmptyString());
    }

    @Test
    void shouldReturnServerErrorWhenBinLookupFailureFlagIsSet() {
        given()
                .spec(binLookup())
                .queryParam("fail", true)
        .when()
                .get("/api/bin/400000")
        .then()
                .statusCode(500)
                .body(isEmptyString());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void shouldPreserveLookupResultWhenArtificialDelayIsRequested(int delay) {
        given()
                .spec(binLookup())
                .queryParam("delay", delay)
        .when()
                .get("/api/bin/400000")
        .then()
                .statusCode(200)
                .body("bin", equalTo("400000"))
                .body("issuerId", equalTo("ISS001"));
    }

    @ParameterizedTest
    @CsvSource({"delay, invalid", "fail, invalid"})
    void shouldRejectUnparseableQueryWhenBinLookupParameterTypeIsInvalid(String parameter, String value) {
        given()
                .spec(binLookup())
                .queryParam(parameter, value)
        .when()
                .get("/api/bin/400000")
        .then()
                .statusCode(400)
                .body("status", equalTo(400))
                .body("error", equalTo("Bad Request"));
    }
}
