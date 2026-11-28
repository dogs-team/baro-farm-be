package com.barofarm.payment.payment.infrastructure.rest;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.barofarm.payment.payment.application.dto.request.TossPaymentConfirmCommand;
import com.barofarm.payment.payment.config.TossPaymentProperties;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

class TossPaymentClientTest {
    @Test
    void approvalSendsTheSameIdempotencyHeader() {
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(rest).build();
        TossPaymentProperties properties = new TossPaymentProperties();
        properties.setSecretKey("test-secret");
        TossPaymentClient client = new TossPaymentClient(rest, properties);
        String key = UUID.nameUUIDFromBytes("confirm:pk".getBytes(StandardCharsets.UTF_8)).toString();
        for (int i = 0; i < 2; i++) {
            server.expect(requestTo("https://api.tosspayments.com/v1/payments/confirm"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Idempotency-Key", key))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        }
        TossPaymentConfirmCommand command = new TossPaymentConfirmCommand("pk", "order", 1000L);
        client.confirm(command);
        client.confirm(command);
        server.verify();
    }
}
