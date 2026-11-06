package com.processing.service;

import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.authorization.AuthorizationResponse;
import com.processing.common.dto.authorization.RollbackRequest;
import com.processing.common.dto.authorization.RollbackResponse;
import com.processing.exception.AuthorizationException;
import com.processing.support.SwitchFixtures;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.event.RetryOnErrorEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.params.provider.Arguments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthorizationClientTest {

    @Mock
    private RestClient restClient;

    private CircuitBreaker circuitBreaker;
    private Retry retry;
    private AuthorizationClient client;

    @BeforeEach
    void setUp() {
        retry = Retry.of("authorization-test", RetryConfig.custom()
                .maxAttempts(3)
                .intervalFunction(attempt -> 0L)
                .build());
        circuitBreaker = CircuitBreaker.ofDefaults("authorization-test");
        client = new AuthorizationClient(SwitchFixtures.properties(), restClient, retry, circuitBreaker);
    }

    @ParameterizedTest
    @MethodSource("validAuthorizationResponses")
    void shouldReturnDecisionWhenAuthorizationResponseIsValid(AuthorizationResponse expected) {
        // Arrange
        AuthorizationRequest request = SwitchFixtures.routedRequest();
        RestClient.ResponseSpec responseSpec = stubPost("http://authorization/api/internal/authorize", request);
        when(responseSpec.body(AuthorizationResponse.class)).thenReturn(expected);

        // Act
        AuthorizationResponse response = client.authorize(request);

        // Assert
        assertThat(response).isSameAs(expected);
    }

    @ParameterizedTest
    @MethodSource("invalidAuthorizationResponses")
    void shouldRejectResponseWhenAuthorizationBodyOrStatusIsInvalid(AuthorizationResponse invalidResponse) {
        // Arrange
        AuthorizationRequest request = SwitchFixtures.routedRequest();
        RestClient.ResponseSpec responseSpec = stubPost("http://authorization/api/internal/authorize", request);
        when(responseSpec.body(AuthorizationResponse.class)).thenReturn(invalidResponse);

        // Act
        AuthorizationException exception = assertThrows(AuthorizationException.class, () -> client.authorize(request));

        // Assert
        assertThat(exception).hasMessageContaining("Invalid response from Authorization");
        assertThat(exception.getStan()).isEqualTo(request.stan());
    }

    @Test
    void shouldRecoverWhenTransientFailureIsFollowedByValidResponse() {
        // Arrange
        AuthorizationRequest request = SwitchFixtures.routedRequest();
        AuthorizationResponse expected = SwitchFixtures.approved();
        RestClient.ResponseSpec responseSpec = stubPost("http://authorization/api/internal/authorize", request);
        when(responseSpec.body(AuthorizationResponse.class))
                .thenThrow(new ResourceAccessException("temporary connection error"))
                .thenReturn(expected);

        // Act
        AuthorizationResponse response = client.authorize(request);

        // Assert
        assertThat(response).isSameAs(expected);
    }

    @ParameterizedTest
    @MethodSource("authorizationFailures")
    void shouldReportLastErrorWhenAuthorizationAttemptsAreExhausted(RuntimeException failure, String lastError) {
        // Arrange
        AuthorizationRequest request = SwitchFixtures.routedRequest();
        List<RetryOnErrorEvent> exhaustionEvents = new ArrayList<>();
        retry.getEventPublisher().onError(exhaustionEvents::add);
        when(restClient.post()).thenThrow(failure);

        // Act
        AuthorizationException exception = assertThrows(AuthorizationException.class, () -> client.authorize(request));

        // Assert
        assertThat(exception).hasMessageContaining("after 3 attempts").hasMessageContaining(lastError);
        assertThat(exception.getStan()).isEqualTo(request.stan());
        assertThat(exhaustionEvents).singleElement().satisfies(event -> {
            assertThat(event.getNumberOfRetryAttempts()).isEqualTo(3);
            assertThat(event.getLastThrowable()).isSameAs(failure);
        });
    }

    @Test
    void shouldRejectCallWhenAuthorizationCircuitIsOpen() {
        // Arrange
        AuthorizationRequest request = SwitchFixtures.routedRequest();
        circuitBreaker.transitionToOpenState();

        // Act
        AuthorizationException exception = assertThrows(AuthorizationException.class, () -> client.authorize(request));

        // Assert
        assertThat(exception).hasMessageContaining("Circuit breaker open");
        verifyNoInteractions(restClient);
    }

    @ParameterizedTest
    @ValueSource(strings = {"APPROVED", "DECLINED"})
    void shouldReturnRollbackDecisionWhenResponseStatusIsValid(String status) {
        // Arrange
        AuthorizationRequest original = SwitchFixtures.routedRequest();
        String rrn = "123456789012";
        RollbackRequest expectedBody = new RollbackRequest(rrn, original.pan(), original.amount());
        RestClient.ResponseSpec responseSpec = stubPost("http://authorization/api/internal/rollback", expectedBody);
        RollbackResponse expected = new RollbackResponse(rrn, "00", status, null, 1);
        when(responseSpec.body(RollbackResponse.class)).thenReturn(expected);

        // Act
        RollbackResponse response = client.rollback(original, rrn);

        // Assert
        assertThat(response).isSameAs(expected);
    }

    @ParameterizedTest
    @MethodSource("invalidRollbackResponses")
    void shouldReturnNoRollbackResultWhenResponseBodyOrStatusIsInvalid(RollbackResponse invalidResponse) {
        // Arrange
        AuthorizationRequest original = SwitchFixtures.routedRequest();
        String rrn = "123456789012";
        RestClient.ResponseSpec responseSpec = stubPost("http://authorization/api/internal/rollback",
                new RollbackRequest(rrn, original.pan(), original.amount()));
        when(responseSpec.body(RollbackResponse.class)).thenReturn(invalidResponse);

        // Act
        RollbackResponse response = client.rollback(original, rrn);

        // Assert
        assertThat(response).isNull();
    }

    @Test
    void shouldReturnNoRollbackResultWhenAuthorizationIsUnavailable() {
        // Arrange
        when(restClient.post()).thenThrow(new ResourceAccessException("connection refused"));

        // Act
        RollbackResponse response = client.rollback(SwitchFixtures.routedRequest(), "123456789012");

        // Assert
        assertThat(response).isNull();
    }

    @Test
    void shouldReportHealthyWhenHealthRequestSucceeds() {
        // Arrange
        RestClient.RequestHeadersUriSpec<?> getSpec = mock(RestClient.RequestHeadersUriSpec.class);
        RestClient.ResponseSpec responseSpec = mock(RestClient.ResponseSpec.class);
        doReturn(getSpec).when(restClient).get();
        doReturn(getSpec).when(getSpec).uri("http://authorization/health");
        when(getSpec.retrieve()).thenReturn(responseSpec);

        // Act
        String status = client.checkHealth();

        // Assert
        assertThat(status).isEqualTo("ok");
    }

    @Test
    void shouldReportUnhealthyWhenHealthRequestFails() {
        // Arrange
        when(restClient.get()).thenThrow(new ResourceAccessException("connection refused"));

        // Act
        String status = client.checkHealth();

        // Assert
        assertThat(status).isEqualTo("down");
    }

    private RestClient.ResponseSpec stubPost(String uri, Object body) {
        RestClient.RequestBodyUriSpec postSpec = mock(RestClient.RequestBodyUriSpec.class);
        RestClient.ResponseSpec responseSpec = mock(RestClient.ResponseSpec.class);
        when(restClient.post()).thenReturn(postSpec);
        when(postSpec.uri(uri)).thenReturn(postSpec);
        when(postSpec.body(body)).thenReturn(postSpec);
        when(postSpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.onStatus(any(), any())).thenReturn(responseSpec);
        return responseSpec;
    }

    private static Stream<AuthorizationResponse> validAuthorizationResponses() {
        return Stream.of(SwitchFixtures.approved(), SwitchFixtures.declined());
    }

    private static Stream<Arguments> invalidAuthorizationResponses() {
        return Stream.of(
                Arguments.of((Object) null),
                Arguments.of(new AuthorizationResponse("0110", "000123", null, null, "00", "PENDING", null, 0)),
                Arguments.of(new AuthorizationResponse("0110", "000123", null, null, "00", null, null, 0)));
    }

    private static Stream<Arguments> authorizationFailures() {
        return Stream.of(
                Arguments.of(new ResourceAccessException("connection refused"), "connection refused"),
                Arguments.of(new IllegalStateException("outer error", new IllegalArgumentException("inner error")),
                        "inner error"));
    }

    private static Stream<Arguments> invalidRollbackResponses() {
        return Stream.of(
                Arguments.of((Object) null),
                Arguments.of(new RollbackResponse("123456789012", "00", "PENDING", null, 0)),
                Arguments.of(new RollbackResponse("123456789012", "00", null, null, 0)));
    }
}
