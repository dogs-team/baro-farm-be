package com.barofarm.payment.payment.infrastructure.rest;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;

import com.barofarm.exception.CustomException;
import com.barofarm.payment.payment.application.dto.request.TossPaymentConfirmCommand;
import com.barofarm.payment.payment.config.TossPaymentProperties;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.retry.annotation.EnableRetry;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

class TossPaymentRetryTest {
    @Configuration
    @EnableRetry
    static class Config {
        @Bean
        RestTemplate rest() {
            return new RestTemplate();
        }
        @Bean
        TossPaymentClient client(RestTemplate rest) {
            TossPaymentProperties properties = new TossPaymentProperties();
            properties.setSecretKey("test-secret");
            return new TossPaymentClient(rest, properties);
        }
    }

    @Test
    void springProxyRetriesThreeTimesWithSameIdempotencyKey() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Config.class)) {
            MockRestServiceServer server = MockRestServiceServer.bindTo(context.getBean(RestTemplate.class)).build();
            String key = UUID.nameUUIDFromBytes("confirm:pk".getBytes(StandardCharsets.UTF_8)).toString();
            for (int attempt = 0; attempt < 3; attempt++) {
                server.expect(requestTo("https://api.tosspayments.com/v1/payments/confirm"))
                    .andExpect(header("Idempotency-Key", key)).andRespond(withServerError());
            }
            assertThrows(TossRetryableException.class, () -> context.getBean(TossPaymentClient.class)
                .confirmOrder(new TossPaymentConfirmCommand("pk", "order", 1000L)));
            server.verify();
        }
    }

    @Test
    void rejectionAfterTimeoutEquivalentFailureRemainsUncertain() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Config.class)) {
            MockRestServiceServer server = MockRestServiceServer.bindTo(context.getBean(RestTemplate.class)).build();
            server.expect(requestTo("https://api.tosspayments.com/v1/payments/confirm")).andRespond(withServerError());
            server.expect(requestTo("https://api.tosspayments.com/v1/payments/confirm")).andRespond(withBadRequest());
            assertThrows(TossPaymentUncertainException.class, () -> context.getBean(TossPaymentClient.class)
                .confirmOrder(new TossPaymentConfirmCommand("pk", "order", 1000L)));
            server.verify();
        }
    }

    @Test
    void socketTimeoutIsRetriedAndCanSucceed() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Config.class)) {
            MockRestServiceServer server = MockRestServiceServer.bindTo(context.getBean(RestTemplate.class)).build();
            server.expect(requestTo("https://api.tosspayments.com/v1/payments/confirm"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                    .withException(new java.net.SocketTimeoutException("timeout")));
            server.expect(requestTo("https://api.tosspayments.com/v1/payments/confirm"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                    .withSuccess("{}", org.springframework.http.MediaType.APPLICATION_JSON));
            context.getBean(TossPaymentClient.class)
                .confirmOrder(new TossPaymentConfirmCommand("pk", "order", 1000L));
            server.verify();
        }
    }

    @Test
    void businessRejectionIsNotRetried() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Config.class)) {
            MockRestServiceServer server = MockRestServiceServer.bindTo(context.getBean(RestTemplate.class)).build();
            server.expect(requestTo("https://api.tosspayments.com/v1/payments/confirm")).andRespond(withBadRequest());
            assertThrows(CustomException.class, () -> context.getBean(TossPaymentClient.class)
                .confirmOrder(new TossPaymentConfirmCommand("pk", "order", 1000L)));
            server.verify();
        }
    }
}
