package com.barofarm.ai.search.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

/** 실제 모델을 호출하지 않고 검색어 벡터를 받아들이는 조건과 토큰 집계를 확인한다. */
class QueryEmbeddingClientTest {

    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
        metrics.close();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(floats = {Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY})
    @DisplayName("벡터 뒷부분에 값이 빠지거나 유한하지 않은 숫자가 있으면 검색에 사용하지 않는다")
    void rejectsInvalidCoordinateAfterNonZeroValue(Float lastValue) throws IOException {
        Float[] vector = zeros();
        vector[0] = 1f;
        vector[767] = lastValue;

        assertInvalidVector(vector);
    }

    @Test
    @DisplayName("768개 값이 모두 0이면 검색에 사용하지 않는다")
    void rejectsZeroVector() throws IOException {
        assertInvalidVector(zeros());
    }

    @Test
    @DisplayName("마지막 값만 0이 아니어도 벡터를 반환하고 같은 검색어의 토큰은 한 번만 집계한다")
    void cachesValidVectorAndCountsTokensOnce() throws Exception {
        Float[] vector = zeros();
        vector[767] = -1f;
        QueryEmbeddingClient client = clientReturning(vector);

        assertThat(client.embed("감자")).containsExactly(vector);
        assertThat(client.embed("감자")).containsExactly(vector);
        assertThat(metrics.get("baro.search.embedding.tokens").counter().count()).isEqualTo(2);
    }

    private void assertInvalidVector(Float[] vector) throws IOException {
        QueryEmbeddingClient client = clientReturning(vector);

        assertThatThrownBy(() -> client.embed("감자"))
            .isInstanceOf(IOException.class)
            .hasRootCauseMessage("Unexpected embedding shape");
        assertThat(metrics.find("baro.search.embedding.tokens").counter()).isNull();
    }

    private Float[] zeros() {
        Float[] vector = new Float[768];
        Arrays.fill(vector, 0f);
        return vector;
    }

    private QueryEmbeddingClient clientReturning(Float[] vector) throws IOException {
        ObjectMapper json = new ObjectMapper();
        byte[] body = json.writeValueAsBytes(Map.of(
            "model", "text-embedding-3-small",
            "data", List.of(Map.of("index", 0, "embedding", vector)),
            "usage", Map.of("total_tokens", 2)));

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/embeddings", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();

        var environment = new MockEnvironment()
            .withProperty("OPENAI_API_KEY", "test")
            .withProperty("spring.ai.openai.base-url", "http://127.0.0.1:" + server.getAddress().getPort());
        return new QueryEmbeddingClient(json, metrics, environment);
    }
}
