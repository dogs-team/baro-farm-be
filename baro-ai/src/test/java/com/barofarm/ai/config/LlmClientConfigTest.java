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
import org.springframework.mock.env.MockEnvironment;

/**
 * 요청 경로 전용 채팅 클라이언트가 실제로 조립되는지 확인한다.
 *
 * <p>이 확인이 필요한 이유는 이 빈만 자동설정을 거치지 않기 때문이다. 배치 경로 클라이언트는 Spring AI가
 * 만들어 주지만, 요청 경로는 짧은 타임아웃을 가진 클라이언트로 모델을 직접 조립한다. 조립에 필요한 것을
 * 하나라도 빠뜨리면 애플리케이션이 뜨는 순간에야 드러나고, 이 저장소에는 기동을 확인하는 테스트가 없어
 * 그때까지 아무도 모른다. 그래서 조립만 따로 떼어 여기서 확인한다. 실제 호출은 하지 않는다.
 */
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

    /** 추천용 클라이언트를 구성할 때 필요한 OpenAI 키 설정을 확인한다. */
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
    @DisplayName("요청 경로 옵션은 429에도 딱 한 번만 요청한다 — SDK 기본 재시도가 붙지 않았다")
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
            assertThat(requests.get()).as("우리 옵션은 정확히 한 번 요청한다").isEqualTo(1);
        } finally {
            stub.stop(0);
        }
    }
}
