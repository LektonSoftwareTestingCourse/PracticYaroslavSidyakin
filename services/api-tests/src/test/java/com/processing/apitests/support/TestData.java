package com.processing.apitests.support;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;

public final class TestData {
    private static final AtomicInteger TRACE = new AtomicInteger(ThreadLocalRandom.current().nextInt(900000));

    private TestData() {
    }

    public static Map<String, Object> card() {
        return card(1000000, 15000000, 300000000, "ACTIVE");
    }

    public static Map<String, Object> card(long balance, long daily, long monthly, String status) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("bin", "400000");
        request.put("cardholderName", "API TEST");
        request.put("currencyCode", "643");
        request.put("dailyLimit", daily);
        request.put("monthlyLimit", monthly);
        request.put("initialBalance", balance);
        Map<String, Object> result = given().spec(ApiSupport.cards()).body(request)
            .when().post("/api/cards")
            .then().statusCode(201).body("pan", matchesPattern("\\d{16}"))
            .extract().jsonPath().getMap("$");
        return given().spec(ApiSupport.cards()).body(Map.of("status", status))
            .when().patch("/api/cards/{pan}", result.get("pan"))
            .then().statusCode(200).body("status", equalTo(status))
            .extract().jsonPath().getMap("$");
    }

    public static Map<String, Object> transaction(Map<String, Object> card) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("mti", "0100");
        request.put("stan", stan());
        request.put("pan", card.get("pan"));
        request.put("processingCode", "000000");
        request.put("amount", 100);
        request.put("currencyCode", "643");
        request.put("transmissionDateTime", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        request.put("terminalId", "TERM0001");
        request.put("terminalType", "POS");
        request.put("merchantId", "MER" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        request.put("mcc", "5411");
        request.put("acquirerId", "ACQ001");
        return request;
    }

    public static Map<String, Object> authorization(Map<String, Object> card) {
        Map<String, Object> request = transaction(card);
        request.put("issuerId", card.get("issuerId"));
        return request;
    }

    public static Map<String, Object> logTransaction() {
        Map<String, Object> request = transaction(Map.of("pan", pan()));
        request.put("id", UUID.randomUUID().toString());
        request.put("rrn", rrn());
        request.put("issuerId", "ISS001");
        request.put("acquiringFee", 0);
        request.put("status", "APPROVED");
        request.put("declineReason", null);
        request.put("authCode", "ABC123");
        request.put("processingTimeMs", 0);
        request.put("createdAt", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        return request;
    }

    public static String stan() {
        return String.format("%06d", TRACE.incrementAndGet() % 1000000);
    }

    public static String rrn() {
        return String.format("%012d", ThreadLocalRandom.current().nextLong(1000000000000L));
    }

    public static String pan() {
        String prefix = "400000" + String.format("%09d", ThreadLocalRandom.current().nextInt(1000000000));
        int sum = 0;
        for (int i = 0; i < prefix.length(); i++) {
            int digit = prefix.charAt(i) - '0';
            if (i % 2 == 0) {
                digit *= 2;
                digit = digit > 9 ? digit - 9 : digit;
            }
            sum += digit;
        }
        return prefix + (10 - sum % 10) % 10;
    }
}
