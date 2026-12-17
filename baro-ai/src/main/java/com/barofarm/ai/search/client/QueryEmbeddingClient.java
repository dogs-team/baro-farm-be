package com.barofarm.ai.search.client;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 검색어를 상품과 비교할 수 있는 숫자 목록(벡터)으로 변환한다. */
@Component
@ConditionalOnProperty(name = "baro.search.hybrid.enabled", havingValue = "true")
public class QueryEmbeddingClient {
    /** 상품을 색인할 때 사용한 모델과 벡터 크기가 같아야 검색어와 상품을 비교할 수 있다. */
    public static final String MODEL = "text-embedding-3-small";
    static final int DIMENSIONS = 768;

    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    private final AsyncCache<String, List<Float>> cache = Caffeine.newBuilder()
        .maximumSize(1_000).expireAfterWrite(Duration.ofMinutes(10)).buildAsync();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final URI endpoint;
    private final String apiKey;

    QueryEmbeddingClient(ObjectMapper json, MeterRegistry metrics, Environment environment) {
        this.json = json;
        this.metrics = metrics;
        this.apiKey = environment.getRequiredProperty("OPENAI_API_KEY");
        this.endpoint = URI.create(environment.getProperty("spring.ai.openai.base-url", "https://api.openai.com")
            + "/v1/embeddings");
    }

    record Embedding(Integer index, List<Float> embedding) {}
    record Usage(@JsonProperty("total_tokens") int totalTokens) {}
    record Result(String model, List<Embedding> data, Usage usage) {}

    /** 같은 검색어를 동시에 입력한 요청들은 한 번의 모델 호출 결과를 공유한다. */
    public List<Float> embed(String query) throws IOException, InterruptedException {
        var sharedEmbedding = cache.get(hash(query), (key, executor) -> requestEmbedding(query));
        try {
            return sharedEmbedding.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException failure) {
            throw new IOException("Search embedding unavailable", failure);
        }
    }

    /** 캐시 키에 사용자가 입력한 검색어 원문을 남기지 않는다. */
    private static String hash(String query) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(query.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private CompletableFuture<List<Float>> requestEmbedding(String query) {
        HttpRequest request;
        try {
            request = buildRequest(query);
        } catch (IOException failure) {
            return CompletableFuture.failedFuture(failure);
        }

        metrics.counter("baro.search.embedding.calls").increment();
        var transport = client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        // 응답 헤더만 도착하고 본문 전송이 멈추는 경우에도 제한 시간을 적용한다.
        return transport.thenApply(this::decode)
            .orTimeout(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
            .whenComplete((result, failure) -> {
                if (failure != null) {
                    transport.cancel(true);
                }
            });
    }

    private HttpRequest buildRequest(String query) throws IOException {
        byte[] payload = json.writeValueAsBytes(Map.of("model", MODEL, "dimensions", DIMENSIONS, "input", query));
        return HttpRequest.newBuilder(endpoint)
            .timeout(TIMEOUT)
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiKey)
            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
            .build();
    }

    private List<Float> decode(HttpResponse<byte[]> response) {
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Embedding HTTP " + response.statusCode());
        }
        Result result = readResult(response.body());
        List<Float> vector = validatedVector(result);
        if (result.usage() != null && result.usage().totalTokens() >= 0) {
            metrics.counter("baro.search.embedding.tokens").increment(result.usage().totalTokens());
        }
        return List.copyOf(vector);
    }

    private Result readResult(byte[] body) {
        try {
            return json.readValue(body, Result.class);
        } catch (IOException malformed) {
            // JSON 변환 오류를 그대로 전달하면 캐시의 실패 로그에 응답 본문이나 검색어가 남을 수 있다.
            throw new IllegalStateException("Malformed embedding response");
        }
    }

    /** 검색어 하나만 보냈으므로 응답도 첫 번째 입력에 해당하는 벡터 하나여야 한다. */
    private static List<Float> validatedVector(Result result) {
        if (result == null || !MODEL.equals(result.model()) || result.data() == null || result.data().size() != 1) {
            throw new IllegalStateException("Unexpected embedding model or result count");
        }
        Embedding item = result.data().getFirst();
        if (item == null || !Integer.valueOf(0).equals(item.index()) || !isUsableVector(item.embedding())) {
            throw new IllegalStateException("Unexpected embedding shape");
        }
        return item.embedding();
    }

    private static boolean isUsableVector(List<Float> vector) {
        if (vector == null || vector.size() != DIMENSIONS) {
            return false;
        }
        boolean hasNonZeroValue = false;
        for (Float value : vector) {
            if (value == null || !Float.isFinite(value)) {
                return false;
            }
            if (value != 0f) {
                hasNonZeroValue = true;
            }
        }
        // 모든 값이 0이면 벡터의 방향이 없어 상품 벡터와의 코사인 유사도를 계산할 수 없다.
        return hasNonZeroValue;
    }
}
