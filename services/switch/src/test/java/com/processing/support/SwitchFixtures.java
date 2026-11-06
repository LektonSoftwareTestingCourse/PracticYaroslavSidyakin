package com.processing.support;

import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.authorization.AuthorizationResponse;
import com.processing.config.SwitchProperties;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class SwitchFixtures {

    private SwitchFixtures() {
    }

    public static SwitchProperties properties() {
        return propertiesWithBackoff(List.of(10L, 20L, 40L));
    }

    public static SwitchProperties propertiesWithBackoff(List<Long> backoff) {
        return new SwitchProperties(
                "1.0.0",
                Map.of("400000", "ISS001", "400001", "ISS002", "400002", "ISS003",
                        "400003", "ISS004", "400004", "ISS005"),
                "http://authorization", "http://logger", "http://merchant",
                new SwitchProperties.HttpProperties(1000, 2000, 2000),
                new SwitchProperties.RetryProperties(3, backoff),
                new SwitchProperties.CircuitBreakerSection(
                        new SwitchProperties.CircuitBreakerProperties(50, 10, 3, 10000)));
    }

    public static AuthorizationRequest request() {
        return request("4000001234560001");
    }

    public static AuthorizationRequest request(String pan) {
        return new AuthorizationRequest(
                "0100", "000123", pan, "000000", new BigDecimal("100.00"), "643",
                Instant.parse("2026-06-05T12:00:00Z"), "TERM001", "POS", "MERCHANT",
                "5411", "ACQ001", null);
    }

    public static AuthorizationRequest routedRequest() {
        return new AuthorizationRequest(
                "0100", "000123", "4000001234560001", "000000", new BigDecimal("100.00"), "643",
                Instant.parse("2026-06-05T12:00:00Z"), "TERM0010", "POS", "MERCHANT0000000",
                "5411", "ACQ001", "ISS001");
    }

    public static AuthorizationResponse approved() {
        return new AuthorizationResponse("0110", "000123", "123456789012", "ABC123", "00", "APPROVED", null, 17);
    }

    public static AuthorizationResponse declined() {
        return new AuthorizationResponse("0110", "000123", null, null, "51", "DECLINED", "INSUFFICIENT_FUNDS", 12);
    }
}
