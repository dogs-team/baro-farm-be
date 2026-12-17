package com.barofarm.ai.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.barofarm.ai.common.llm.LlmGateway;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;

/** 사용자 요청용과 일괄 처리용 모델 클라이언트의 선택 기준과 호출 옵션을 확인한다. */
class LlmClientConfigTest {

    private record Answer(String text) { }

    @Test
    @DisplayName("선택 모델 교체는 해당 요청에만 적용하고 추론 강도와 출력 형식은 유지한다")
    void choiceModelOverridesOnlyOneRequest() throws Exception {
        var requests = new LinkedBlockingQueue<JsonNode>();
        var mapper = new ObjectMapper();
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/chat/completions", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
        });
        stub.start();
        try {
            var env = new MockEnvironment().withProperty("OPENAI_API_KEY", "test-key")
                .withProperty("spring.ai.openai.base-url", "http://127.0.0.1:" + stub.getAddress().getPort());
            var config = new LlmClientConfig();
            var interactive = config.openAiInteractiveChatClient(env, ObservationRegistry.NOOP);
            var gateway = new LlmGateway(config.openAiBatchChatClient(env, ObservationRegistry.NOOP),
                interactive, new SimpleMeterRegistry());
            gateway.callInteractive("choice", Answer.class, "gpt-6.1-terra");
            gateway.callInteractive("choice", Answer.class, "");
            assertThat(requests).hasSize(2);
            for (String model : java.util.List.of("gpt-6.1-terra", "gpt-6-luna")) {
                var body = requests.remove();
                assertThat(body.path("model").asText()).isEqualTo(model);
                assertThat(body.path("reasoning_effort").asText()).isEqualTo("none");
                assertThat(body.path("response_format").path("type").asText()).isEqualTo("json_schema");
            }
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @DisplayName("이름을 지정하지 않거나 chatClient로 요청하면 일괄 처리용 클라이언트를 받는다")
    void batchClientIsTheDefault() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(new MockEnvironment().withProperty("OPENAI_API_KEY", "test-key"));
            context.registerBean(ObservationRegistry.class, () -> ObservationRegistry.NOOP);
            context.register(LlmClientConfig.class);
            context.refresh();

            var batch = context.getBean("recommendationBatchChatClient", ChatClient.class);
            assertThat(context.getBean(ChatClient.class)).isSameAs(batch);
            assertThat(context.getBean("chatClient")).isSameAs(batch);
            assertThat(context.getBean("interactiveChatClient")).isNotSameAs(batch);
        }
    }

    @Test
    void recommendationClientsRequireOpenAiKey() {
        var config = new LlmClientConfig();
        var env = new MockEnvironment();
        assertThatThrownBy(() -> config.openAiInteractiveChatClient(env, ObservationRegistry.NOOP))
            .isInstanceOf(IllegalStateException.class);
        env.setProperty("OPENAI_API_KEY", "test-key");
        assertThat(config.openAiInteractiveChatClient(env, ObservationRegistry.NOOP))
            .isNotSameAs(config.openAiBatchChatClient(env, ObservationRegistry.NOOP));
    }

    @Test
    @DisplayName("사용자 요청 중 모델이 HTTP 429를 반환해도 재시도하지 않는다")
    void interactiveOptions_doNotRetry() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{\"error\":{\"code\":429,\"message\":\"quota\",\"status\":\"RESOURCE_EXHAUSTED\"}}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(429, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        stub.start();
        String baseUrl = "http://127.0.0.1:" + stub.getAddress().getPort();
        try {
            var env = new MockEnvironment().withProperty("OPENAI_API_KEY", "test-key")
                .withProperty("spring.ai.openai.base-url", baseUrl);
            var client = new LlmClientConfig().openAiInteractiveChatClient(env, ObservationRegistry.NOOP);
            assertThatThrownBy(() -> client.prompt().user("hi").call().content())
                .isInstanceOf(RuntimeException.class);
            assertThat(requests.get()).isEqualTo(1);
        } finally {
            stub.stop(0);
        }
    }
}
