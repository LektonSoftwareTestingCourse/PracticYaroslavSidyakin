package com.processing.service;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.config.RabbitMQConfig;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class LoggerClientTest {

    @Test
    void shouldPublishTransactionWhenBrokerCallSucceeds() {
        // Arrange
        RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
        TransactionRequest transaction = mock(TransactionRequest.class);
        LoggerClient client = new LoggerClient(rabbitTemplate);

        // Act
        boolean published = client.log(transaction);

        // Assert
        assertThat(published).isTrue();
        verify(rabbitTemplate).convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, transaction);
    }

    @Test
    void shouldReportPublicationFailureWhenBrokerCallThrows() {
        // Arrange
        RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
        TransactionRequest transaction = mock(TransactionRequest.class);
        doThrow(new AmqpException("broker unavailable")).when(rabbitTemplate)
                .convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, transaction);
        LoggerClient client = new LoggerClient(rabbitTemplate);

        // Act
        boolean published = client.log(transaction);

        // Assert
        assertThat(published).isFalse();
    }
}
