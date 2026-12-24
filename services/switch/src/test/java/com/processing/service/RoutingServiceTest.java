package com.processing.service;

import com.processing.exception.UnknownBinException;
import com.processing.support.SwitchFixtures;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RoutingServiceTest {

    @ParameterizedTest
    @CsvSource({
            "4000001234560001, ISS001",
            "4000011234560001, ISS002",
            "4000021234560001, ISS003",
            "4000031234560001, ISS004",
            "4000041234560001, ISS005",
            "400000, ISS001"
    })
    void shouldResolveIssuerWhenBinIsKnown(String pan, String expectedIssuer) {
        // Arrange
        RoutingService service = new RoutingService(SwitchFixtures.properties());

        // Act
        String issuer = service.getIssuerIdByPan(pan);

        // Assert
        assertThat(issuer).isEqualTo(expectedIssuer);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"40000", "9999991234560001"})
    void shouldRejectPanWhenBinCannotBeResolved(String pan) {
        // Arrange
        RoutingService service = new RoutingService(SwitchFixtures.properties());

        // Act
        UnknownBinException exception = assertThrows(UnknownBinException.class, () -> service.getIssuerIdByPan(pan));

        // Assert
        assertThat(exception).hasMessageContaining("Unknown BIN");
    }
}
