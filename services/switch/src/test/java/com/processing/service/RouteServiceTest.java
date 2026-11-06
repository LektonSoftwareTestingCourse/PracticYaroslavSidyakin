package com.processing.service;

import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.authorization.AuthorizationResponse;
import com.processing.common.dto.authorization.RollbackResponse;
import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.exception.AuthorizationException;
import com.processing.exception.UnknownBinException;
import com.processing.support.SwitchFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.stream.Stream;

import org.junit.jupiter.params.provider.Arguments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RouteServiceTest {

    @Mock
    private RoutingService routingService;
    @Mock
    private AuthorizationClient authorizationClient;
    @Mock
    private AcquiringFeeClient acquiringFeeClient;
    @Mock
    private LoggerClient loggerClient;

    private RouteService service;

    @BeforeEach
    void setUp() {
        service = new RouteService(routingService, authorizationClient, acquiringFeeClient, loggerClient);
    }

    @Test
    void shouldPublishEnrichedTransactionWhenAuthorizationIsApproved() {
        // Arrange
        AuthorizationRequest request = SwitchFixtures.request();
        AuthorizationRequest routedRequest = SwitchFixtures.routedRequest();
        AuthorizationResponse approved = SwitchFixtures.approved();
        BigDecimal fee = new BigDecimal("2.50");
        givenAuthorization(approved, true);
        when(acquiringFeeClient.fetchAcquiringFee(request.transmissionDateTime(), request.stan(), request.pan(),
                "TERM0010", request.amount())).thenReturn(fee);

        // Act
        AuthorizationResponse response = service.route(request);

        // Assert
        assertThat(response).isSameAs(approved);
        verify(authorizationClient).authorize(routedRequest);
        ArgumentCaptor<TransactionRequest> message = ArgumentCaptor.forClass(TransactionRequest.class);
        verify(loggerClient).log(message.capture());
        assertThat(message.getValue()).satisfies(transaction -> {
            assertThat(transaction.id()).isNotNull();
            assertThat(transaction.mti()).isEqualTo("0100");
            assertThat(transaction.stan()).isEqualTo(request.stan());
            assertThat(transaction.pan()).isEqualTo(request.pan());
            assertThat(transaction.rrn()).isEqualTo(approved.rrn());
            assertThat(transaction.authCode()).isEqualTo(approved.authCode());
            assertThat(transaction.status()).isEqualTo(TransactionStatus.APPROVED);
            assertThat(transaction.amount()).isEqualByComparingTo(request.amount());
            assertThat(transaction.currencyCode()).isEqualTo(request.currencyCode());
            assertThat(transaction.terminalId()).isEqualTo("TERM0010");
            assertThat(transaction.terminalType()).isEqualTo(request.terminalType());
            assertThat(transaction.merchantId()).isEqualTo("MERCHANT0000000");
            assertThat(transaction.mcc()).isEqualTo(request.mcc());
            assertThat(transaction.acquirerId()).isEqualTo(request.acquirerId());
            assertThat(transaction.issuerId()).isEqualTo("ISS001");
            assertThat(transaction.acquiringFee()).isEqualByComparingTo(fee);
            assertThat(transaction.processingTimeMs()).isEqualTo(17);
            assertThat(transaction.transmissionDateTime()).isEqualTo(request.transmissionDateTime());
            assertThat(transaction.createdAt()).isNotNull();
        });
        verify(authorizationClient, never()).rollback(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shouldPreserveDeclineWhenPublicationSucceedsOrFails(boolean publicationAccepted) {
        // Arrange
        AuthorizationResponse declined = SwitchFixtures.declined();
        givenAuthorization(declined, publicationAccepted);

        // Act
        AuthorizationResponse response = service.route(SwitchFixtures.request());

        // Assert
        assertThat(response).isSameAs(declined);
        ArgumentCaptor<TransactionRequest> message = ArgumentCaptor.forClass(TransactionRequest.class);
        verify(loggerClient).log(message.capture());
        assertThat(message.getValue().status()).isEqualTo(TransactionStatus.DECLINED);
        assertThat(message.getValue().declineReason()).isEqualTo("INSUFFICIENT_FUNDS");
        verify(authorizationClient, never()).rollback(any(), any());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"40000", "9999991234560001"})
    void shouldReturnInvalidCardWhenBinCannotBeResolved(String pan) {
        // Arrange
        AuthorizationRequest request = SwitchFixtures.request(pan);
        AuthorizationResponse expected = new AuthorizationResponse(
                "0110", "000123", null, null, "14", "DECLINED", "CARD_NOT_FOUND", 0);
        when(routingService.getIssuerIdByPan(pan)).thenThrow(new UnknownBinException("unresolved"));
        when(loggerClient.log(any())).thenReturn(true);

        // Act
        AuthorizationResponse response = service.route(request);

        // Assert
        assertThat(response).isEqualTo(expected);
        ArgumentCaptor<TransactionRequest> message = ArgumentCaptor.forClass(TransactionRequest.class);
        verify(loggerClient).log(message.capture());
        assertThat(message.getValue().status()).isEqualTo(TransactionStatus.DECLINED);
        assertThat(message.getValue().declineReason()).isEqualTo("CARD_NOT_FOUND");
        verifyNoInteractions(authorizationClient, acquiringFeeClient);
    }

    @Test
    void shouldReturnDeclineWhenAuthorizationIsUnavailable() {
        // Arrange
        AuthorizationRequest request = SwitchFixtures.request();
        AuthorizationResponse expected = new AuthorizationResponse(
                "0110", "000123", null, null, "05", "DECLINED", "Authorization service unavailable", 0);
        when(routingService.getIssuerIdByPan(request.pan())).thenReturn("ISS001");
        when(authorizationClient.authorize(SwitchFixtures.routedRequest()))
                .thenThrow(new AuthorizationException(request.stan(), 3, "connection refused"));
        when(loggerClient.log(any())).thenReturn(true);

        // Act
        AuthorizationResponse response = service.route(request);

        // Assert
        assertThat(response).isEqualTo(expected);
        ArgumentCaptor<TransactionRequest> message = ArgumentCaptor.forClass(TransactionRequest.class);
        verify(loggerClient).log(message.capture());
        assertThat(message.getValue().issuerId()).isEqualTo("ISS001");
        assertThat(message.getValue().status()).isEqualTo(TransactionStatus.DECLINED);
        verifyNoInteractions(acquiringFeeClient);
        verify(authorizationClient, never()).rollback(any(), any());
    }

    @Test
    void shouldPreserveApprovalWhenAcquiringFeeIsUnavailable() {
        // Arrange
        AuthorizationResponse approved = SwitchFixtures.approved();
        givenAuthorization(approved, true);

        // Act
        AuthorizationResponse response = service.route(SwitchFixtures.request());

        // Assert
        assertThat(response).isSameAs(approved);
        ArgumentCaptor<TransactionRequest> message = ArgumentCaptor.forClass(TransactionRequest.class);
        verify(loggerClient).log(message.capture());
        assertThat(message.getValue().acquiringFee()).isNull();
    }

    @ParameterizedTest
    @MethodSource("rollbackResults")
    void shouldRollbackAndReturnSystemErrorWhenApprovedTransactionCannotBePublished(RollbackResponse rollback) {
        // Arrange
        AuthorizationResponse approved = SwitchFixtures.approved();
        AuthorizationResponse expected = new AuthorizationResponse(
                "0110", "000123", null, null, "96", "DECLINED", "System error", 0);
        AuthorizationRequest routedRequest = SwitchFixtures.routedRequest();
        givenAuthorization(approved, false);
        when(authorizationClient.rollback(routedRequest, approved.rrn())).thenReturn(rollback);

        // Act
        AuthorizationResponse response = service.route(SwitchFixtures.request());

        // Assert
        assertThat(response).isEqualTo(expected);
        verify(authorizationClient).rollback(routedRequest, "123456789012");
    }

    @Test
    void shouldPublishZeroProcessingTimeWhenAuthorizationOmitsDuration() {
        // Arrange
        AuthorizationResponse approved = new AuthorizationResponse(
                "0110", "000123", "123456789012", "ABC123", "00", "APPROVED", null, null);
        givenAuthorization(approved, true);

        // Act
        service.route(SwitchFixtures.request());

        // Assert
        ArgumentCaptor<TransactionRequest> message = ArgumentCaptor.forClass(TransactionRequest.class);
        verify(loggerClient).log(message.capture());
        assertThat(message.getValue().processingTimeMs()).isZero();
    }

    private void givenAuthorization(AuthorizationResponse response, boolean publicationAccepted) {
        when(routingService.getIssuerIdByPan(SwitchFixtures.request().pan())).thenReturn("ISS001");
        when(authorizationClient.authorize(SwitchFixtures.routedRequest())).thenReturn(response);
        when(loggerClient.log(any())).thenReturn(publicationAccepted);
    }

    private static Stream<Arguments> rollbackResults() {
        return Stream.of(
                Arguments.of(new RollbackResponse("123456789012", "00", "APPROVED", null, 1)),
                Arguments.of(new RollbackResponse("123456789012", "05", "DECLINED", "rollback failed", 1)),
                Arguments.of((Object) null));
    }
}
