package com.processing.e2e.practice7;

import io.restassured.response.Response;
import org.testng.ITestResult;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;
import org.testng.asserts.SoftAssert;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@Listeners(ScenarioOrder.class)
public class TransactionE2eTest {
    private E2eStack stack;

    @BeforeClass
    public void waitForGateway() {
        E2eStack.awaitReady();
    }

    @BeforeMethod
    public void prepareEvidence(Method method) {
        stack = new E2eStack(method.getAnnotation(Test.class).description());
    }

    @AfterMethod(alwaysRun = true)
    public void saveResult(ITestResult result) {
        stack.snapshot("after");
        stack.save("result.json", Map.of("method", result.getMethod().getMethodName(), "success", result.isSuccess(),
                "failure", result.getThrowable() == null ? "" : result.getThrowable().toString()));
    }

    @Test(description = "SC-001")
    public void shouldApprovePurchaseWhenBalanceAndLimitsAllow() {
        stack.createCard(10000, 5000, 20000);
        SoftAssert check = new SoftAssert();

        Response response = stack.purchase(1500);

        assertResponse(check, response, "APPROVED", "00");
        String rrn = response.jsonPath().getString("rrn");
        var state = stack.snapshot("purchase");
        assertMoney(check, state.get("cards").getFirst().get("available_balance"), "8500", "Balance");
        check.assertEquals(state.get("reservations").size(), 1, "Reservation count");
        assertReservation(check, state.get("reservations"), rrn, "RESERVED", "1500");
        assertUsage(check, state.get("limit_usage"), "1500");
        stack.assertTrace(check, "APPROVED", rrn, 1500, "CardServiceReserveEvent");
        check.assertAll();
    }

    @Test(description = "SC-002")
    public void shouldDeclinePurchaseWhenBalanceIsInsufficient() {
        stack.createCard(500, 5000, 20000);
        SoftAssert check = new SoftAssert();

        Response response = stack.purchase(501);

        assertResponse(check, response, "DECLINED", "51");
        var state = stack.snapshot("declined");
        assertUnchanged(check, state, "500");
        stack.assertTrace(check, "DECLINED", null, 501, "CardServicePatchEvent");
        check.assertAll();
    }

    @Test(description = "SC-003")
    public void shouldDeclinePurchaseWhenDailyLimitIsExceeded() {
        stack.createCard(10000, 1000, 20000);
        SoftAssert check = new SoftAssert();

        Response response = stack.purchase(1001);

        assertResponse(check, response, "DECLINED", "61");
        var state = stack.snapshot("declined");
        assertUnchanged(check, state, "10000");
        stack.assertTrace(check, "DECLINED", null, 1001, "CardServicePatchEvent");
        check.assertAll();
    }

    @Test(description = "SC-004")
    public void shouldRestoreBalanceOnlyOnceWhenRollbackIsRepeated() {
        stack.createCard(10000, 5000, 20000);
        Response purchase = stack.purchase(1500);
        SoftAssert check = new SoftAssert();
        assertResponse(check, purchase, "APPROVED", "00");
        String rrn = purchase.jsonPath().getString("rrn");
        stack.snapshot("before-rollback");

        Response first = stack.rollback("rollback", rrn, 1500);
        Response repeated = stack.rollback("rollback-repeated", rrn, 1500);

        check.assertEquals(first.statusCode(), 200, first.asString());
        check.assertEquals(repeated.statusCode(), 409, repeated.asString());
        var state = stack.snapshot("rollback");
        assertMoney(check, state.get("cards").getFirst().get("available_balance"), "10000", "Restored balance");
        assertMoney(check, stack.card("card-after-rollback").path("availableBalance").asText(), "10000", "Card API balance");
        check.assertEquals(state.get("reservations").size(), 1, "Reservation count after rollback");
        assertReservation(check, state.get("reservations"), rrn, "ROLLED_BACK", "1500");
        check.assertEquals(state.get("reservation_rollbacks").size(), 1, "Rollback count");
        assertUsage(check, state.get("limit_usage"), "1500");
        stack.assertTrace(check, "APPROVED", rrn, 1500, "CardServiceRollbackEvent");
        check.assertAll();
    }

    @Test(description = "SC-005")
    public void shouldDeclineWithoutChangingMoneyWhenAuthorizationIsUnavailable() throws Exception {
        stack.createCard(10000, 5000, 20000);
        SoftAssert check = new SoftAssert();
        stack.controlAuthorization("stop");
        try {
            Response response = stack.purchase(1500);

            assertResponse(check, response, "DECLINED", "05");
            var state = stack.snapshot("unavailable");
            assertUnchanged(check, state, "10000");
            stack.assertTrace(check, "DECLINED", null, 1500, "CardServicePatchEvent");
        } finally {
            stack.controlAuthorization("start");
            E2eStack.awaitReady();
        }
        check.assertAll();
    }

    private void assertResponse(SoftAssert check, Response response, String status, String code) {
        check.assertEquals(response.statusCode(), 200, response.asString());
        check.assertEquals(response.jsonPath().getString("status"), status, "Response status");
        check.assertEquals(response.jsonPath().getString("responseCode"), code, "Response code");
        check.assertEquals(response.jsonPath().getString("stan"), stack.stan(), "Response STAN");
        String rrn = response.jsonPath().getString("rrn");
        String authCode = response.jsonPath().getString("authCode");
        if ("APPROVED".equals(status)) {
            check.assertTrue(rrn != null && rrn.matches("[0-9]{12}"), "RRN must contain 12 digits: " + rrn);
            check.assertTrue(authCode != null && authCode.matches("[A-Za-z0-9]{6}"), "Auth code: " + authCode);
        } else {
            check.assertNull(rrn, "Declined RRN");
            check.assertNull(authCode, "Declined authCode");
        }
    }

    private void assertUnchanged(SoftAssert check, Map<String, List<Map<String, Object>>> state, String balance) {
        assertMoney(check, state.get("cards").getFirst().get("available_balance"), balance, "Unchanged balance");
        check.assertTrue(state.get("reservations").isEmpty(), "No reservation");
        check.assertTrue(state.get("reservation_rollbacks").isEmpty(), "No rollback");
        check.assertTrue(state.get("limit_usage").isEmpty(), "No limit update");
    }

    private void assertUsage(SoftAssert check, List<Map<String, Object>> rows, String amount) {
        check.assertEquals(rows.size(), 1, "Limit row count");
        if (!rows.isEmpty()) {
            assertMoney(check, rows.getFirst().get("daily_amount"), amount, "Daily amount");
            assertMoney(check, rows.getFirst().get("monthly_amount"), amount, "Monthly amount");
        }
    }

    private void assertReservation(SoftAssert check, List<Map<String, Object>> rows, String rrn, String status, String amount) {
        if (!rows.isEmpty()) {
            check.assertEquals(rows.getFirst().get("rrn"), rrn, "Reservation RRN");
            check.assertEquals(rows.getFirst().get("status"), status, "Reservation status");
            assertMoney(check, rows.getFirst().get("reservation_amount"), amount, "Reservation amount");
        }
    }

    private void assertMoney(SoftAssert check, Object value, String expected, String label) {
        check.assertEquals(new BigDecimal(value.toString()).compareTo(new BigDecimal(expected)), 0, label + ": " + value);
    }
}
