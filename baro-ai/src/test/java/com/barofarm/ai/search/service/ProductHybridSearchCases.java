package com.barofarm.ai.search.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.barofarm.ai.AiApplication;
import com.barofarm.ai.common.exception.GlobalExceptionHandler;
import com.barofarm.ai.search.client.QueryEmbeddingClient;
import com.barofarm.ai.search.controller.SearchController;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductIndexRequest;
import com.barofarm.ai.search.dto.ProductSearchRequest;
import com.barofarm.ai.search.dto.ProductSummaryResponse;
import com.barofarm.ai.search.repository.ProductQueryRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 같은 상품을 색인한 뒤 키워드 검색과 벡터 검색을 조합했을 때 상품 순서와 페이지 구성을 확인한다. */
abstract class ProductHybridSearchCases {
    private final ElasticsearchOperations operations;
    private final RestClient elastic;
    private final String address;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<JsonNode> embeddingRequest = new AtomicReference<>();
    private volatile String responseModel = "text-embedding-3-small";
    private volatile float[] responseVector = vector(1, 0);
    private final AtomicInteger embeddingCalls = new AtomicInteger();
    private volatile int embeddingStatus = 200;
    private volatile String malformedResponse;
    private volatile CountDownLatch beforeHeaders;
    private volatile CountDownLatch beforeBody;
    private HttpServer openAi;
    private ConfigurableApplicationContext application;
    private MockMvc mvc;

    ProductHybridSearchCases(ElasticsearchOperations operations, RestClient elastic, String address) {
        this.operations = operations;
        this.elastic = elastic;
        this.address = address;
    }

    @BeforeEach
    void startEmbeddingServer() throws IOException {
        openAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        openAi.createContext("/v1/embeddings", exchange -> {
            try (exchange) {
                CountDownLatch headersGate = beforeHeaders;
                CountDownLatch bodyGate = beforeBody;
                embeddingCalls.incrementAndGet();
                embeddingRequest.set(json.readTree(exchange.getRequestBody()));
                byte[] body = json.writeValueAsBytes(Map.of(
                    "object", "list", "model", responseModel,
                    "data", List.of(Map.of("object", "embedding", "index", 0, "embedding", responseVector)),
                    "usage", Map.of("prompt_tokens", 2, "total_tokens", 2)));
                if (malformedResponse != null) {
                    body = malformedResponse.getBytes(StandardCharsets.UTF_8);
                }
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                if (embeddingStatus == 429) {
                    exchange.sendResponseHeaders(429, -1);
                    return;
                }
                awaitRelease(headersGate);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body, 0, 1);
                exchange.getResponseBody().flush();
                awaitRelease(bodyGate);
                exchange.getResponseBody().write(body, 1, body.length - 1);
            }
        });
        openAi.start();
    }

    private static void awaitRelease(CountDownLatch gate) throws IOException {
        if (gate != null) {
            try {
                gate.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }
    }

    @AfterEach
    void closeApplication() {
        if (application != null) {
            application.close();
        }
        if (openAi != null) {
            openAi.stop(0);
        }
    }

    @Test
    @DisplayName("전략을 설정하지 않으면 키워드에 맞는 전체 상품 수와 다음 페이지를 반환한다")
    void defaultSearchCountsAllKeywordMatches() throws Exception {
        operations.save(IntStream.rangeClosed(1, 105)
            .mapToObj(i -> product(i, "고등어", null)).toList());
        refresh();
        declareSnapshotModel();
        startSearch("--baro.search.hybrid.source-hash=fixture-snapshot");

        JsonNode first = search(0, 10);
        assertPage(first, 0, 10, 105, 11, true);
        assertThat(first.required("content").size()).isEqualTo(10);
        JsonNode last = search(10, 10);
        assertPage(last, 10, 10, 105, 11, false);
        assertThat(last.required("content").size()).isEqualTo(5);
        assertThat(embeddingCalls.get()).isZero();
    }

    @Test
    @DisplayName("하이브리드 페이지는 두 후보의 고유 상품을 한 번씩 반환하고 마지막 페이지를 넘기면 비어 있다")
    void hybridSearchSlicesTheSameFusedListOnEveryPage() throws Exception {
        // 키워드 순위는 같은 판매명의 갱신일 내림차순. 벡터 순위는 (1,0)과의 코사인 유사도 순이다.
        operations.save(List.of(product(3, "고등어", vector(0.8f, 0.6f)),
            product(2, "고등어", null), product(1, "꽁치", vector(1f, 0f)),
            new ProductDocument(id(4), "연어", null, "FISH", "생선", 1500L,
                "ON_SALE", Instant.ofEpochSecond(4), null, vector(1, 0))));
        declareSnapshotModel();
        markVerified(3);
        markVerified(1);
        markVerified(4);
        refresh();
        startSearch("--baro.search.hybrid.enabled=true", "--baro.search.hybrid.source-hash=fixture-snapshot");

        JsonNode first = search(0, 2);
        assertPage(first, 0, 2, 3, 2, true);
        assertThat(ids(first)).containsExactly(id(3), id(1));
        assertThat(first.required("content").get(0).required("productName").textValue()).isEqualTo("고등어");
        assertThat(first.required("content").get(0).required("productCategoryName").textValue()).isEqualTo("생선");
        assertThat(first.required("content").get(0).required("price").longValue()).isEqualTo(1000);

        JsonNode second = search(1, 2);
        assertPage(second, 1, 2, 3, 2, false);
        assertThat(ids(second)).containsExactly(id(2));

        JsonNode beyond = search(2, 2);
        assertPage(beyond, 2, 2, 3, 2, false);
        assertThat(ids(beyond)).isEmpty();

        JsonNode moreExpensive = search("고등어", 0, 2, 1500, 1500, "FISH");
        assertThat(ids(moreExpensive)).containsExactly(id(4));
        assertThat(embeddingCalls.get()).as("같은 원문의 페이지·가격 변경은 벡터 재사용").isEqualTo(1);

        var client = application.getBean(QueryEmbeddingClient.class);
        var cache = (AsyncCache<?, ?>) ReflectionTestUtils.getField(client, "cache");
        assertThat(cache).isNotNull();
        // UTF-8 원문 "고등어"의 SHA-256. 이 시점까지 서로 다른 원문은 하나뿐이다.
        assertThat(cache.synchronous().asMap().keySet()).isEqualTo(
            Set.of("f27dcdaf2369686a4a068d44a4dc662dc3fff724668c6cd2be3a30647e659efb"));
        var policy = cache.synchronous().policy();
        assertThat(policy.eviction().orElseThrow().getMaximum()).isEqualTo(1000);
        assertThat(policy.expireAfterWrite().orElseThrow().getExpiresAfter(TimeUnit.NANOSECONDS))
            .isEqualTo(Duration.ofMinutes(10).toNanos());

        assertThat(ids(search(" 고등어 ", 0, 2, 1500, 1500, "FISH"))).containsExactly(id(4));
        assertThat(embeddingCalls.get()).as("앞뒤 공백이 다른 원문은 별도 임베딩").isEqualTo(2);

        int callsBeforeFilterOnly = embeddingCalls.get();
        for (String blank : Arrays.asList(null, "", "   ")) {
            JsonNode filtered = search(blank, 0, 10, 1000, 1000, "FISH");
            assertThat(ids(filtered)).containsExactlyInAnyOrder(id(1), id(2), id(3));
            assertPage(filtered, 0, 10, 3, 1, false);
        }
        assertThat(embeddingCalls.get()).isEqualTo(callsBeforeFilterOnly);
    }

    @Test
    @DisplayName("두 검색은 판매 상태·카테고리·가격이 맞는 상품을 후보 선정 전에 걸러낸다")
    void filtersProductsBeforeSelectingFiftyCandidates() throws Exception {
        declareSnapshotModel();
        var bulk = new StringBuilder();
        for (int i = 0; i < 51; i++) {
            // 필터를 통과하지 못한 상품을 더 가깝게 배치해, 상위 50개를 고르기 전에 필터가 적용되는지 확인한다.
            appendFixture(bulk, 100 + i, "고등어", "FISH", 1000, "SOLD_OUT", vector(1, 0), "fixture-snapshot");
            appendFixture(bulk, 200 + i, "고등어", "FRUIT", 1000, "ON_SALE", vector(1, 0), "fixture-snapshot");
            appendFixture(bulk, 300 + i, "고등어", "FISH", 899, "ON_SALE", vector(1, 0), "fixture-snapshot");
            appendFixture(bulk, 400 + i, "고등어", "FISH", 1101, "ON_SALE", vector(1, 0), "fixture-snapshot");
        }
        appendFixture(bulk, 1, "꽁치", "FISH", 900, "ON_SALE", vector(0.8f, 0.6f), "fixture-snapshot");
        appendFixture(bulk, 2, "새우", "SHRIMP", 1100, "DISCOUNTED", vector(0.6f, 0.8f), "fixture-snapshot");
        appendFixture(bulk, 3, "고등어", "FISH", 1000, "DISCOUNTED", null, null);
        saveFixtures(bulk);
        startSearch("--baro.search.hybrid.enabled=true", "--baro.search.hybrid.source-hash=fixture-snapshot");

        JsonNode page = search(0, 10, 900, 1100, "FISH", "SHRIMP");
        assertThat(ids(page)).containsExactlyInAnyOrder(id(1), id(2), id(3));
        assertPage(page, 0, 10, 3, 1, false);
    }

    @Test
    @DisplayName("판매명이 바뀌거나 원본이 다른 상품은 벡터 후보에서 빠지고 현재 이름이 맞으면 키워드로 찾는다")
    void changedAndUnverifiedVectorsAreExcludedFromVectorCandidates() throws Exception {
        declareSnapshotModel();
        var bulk = new StringBuilder();
        appendFixture(bulk, 1, "꽁치", "FISH", 1000, "ON_SALE", vector(0.6f, 0.8f), "fixture-snapshot");
        appendFixture(bulk, 2, "꽁치", "FISH", 1000, "ON_SALE", vector(1, 0), "fixture-snapshot");
        appendFixture(bulk, 3, "연어", "FISH", 1000, "ON_SALE", vector(1, 0), "previous-snapshot");
        appendFixture(bulk, 4, "새우", "FISH", 1000, "ON_SALE", vector(1, 0), null);
        appendFixture(bulk, 5, "고등어", "FISH", 1000, "ON_SALE", vector(1, 0), "previous-snapshot");
        saveFixtures(bulk);
        startSearch("--baro.search.hybrid.enabled=true", "--baro.search.hybrid.source-hash=fixture-snapshot");
        application.getBean(ProductIndexService.class).indexProducts(List.of(
            new ProductIndexRequest(id(2), "갈치", null, "FISH", "생선", 1000L, "ON_SALE",
                Instant.ofEpochSecond(1234), null)));
        refresh();

        JsonNode page = search(0, 10);
        assertThat(ids(page)).containsExactlyInAnyOrder(id(1), id(5));
        assertPage(page, 0, 10, 2, 1, false);
    }

    @Test
    @DisplayName("검색어가 있으면 공백을 포함한 원문을 상품 벡터와 같은 모델·768차원으로 요청한다")
    void embedsOriginalQueryUsingCatalogModelAndDimensions() throws Exception {
        declareSnapshotModel();
        var bulk = new StringBuilder();
        appendFixture(bulk, 1, "꽁치", "FISH", 1000, "ON_SALE", vector(1, 0), "fixture-snapshot");
        saveFixtures(bulk);
        startSearch("--baro.search.hybrid.enabled=true", "--baro.search.hybrid.source-hash=fixture-snapshot");

        String original = "  국내산  고등오  ";
        assertThat(ids(search(original, 0, 10, 1000, 1000, "FISH"))).containsExactly(id(1));
        JsonNode request = embeddingRequest.get();
        assertThat(request.required("model").textValue()).isEqualTo("text-embedding-3-small");
        assertThat(request.required("dimensions").intValue()).isEqualTo(768);
        JsonNode input = request.required("input");
        if (input.isArray()) {
            assertThat(input.size()).isEqualTo(1);
            input = input.get(0);
        }
        assertThat(input.textValue()).isEqualTo(original);
    }

    @ParameterizedTest
    @CsvSource({
        "text-embedding-3-large, text-embedding-3-small, 768",
        "text-embedding-3-small, text-embedding-3-large, 768",
        "text-embedding-3-small, text-embedding-3-small, 767"
    })
    @DisplayName("색인·응답 모델이나 벡터 차원이 다르면 기존 키워드 결과와 페이지 정보를 반환한다")
    void mismatchedModelOrDimensionsPreserveKeywordResults(String indexModel, String returnedModel,
                                                          int dimensions) throws Exception {
        declareSnapshotModel(indexModel);
        responseModel = returnedModel;
        responseVector = Arrays.copyOf(vector(1, 0), dimensions);
        var bulk = new StringBuilder();
        appendFixture(bulk, 1, "고등어", "FISH", 1000, "ON_SALE", null, null);
        appendFixture(bulk, 2, "꽁치", "FISH", 1000, "ON_SALE", vector(1, 0), "fixture-snapshot");
        saveFixtures(bulk);
        startSearch("--baro.search.hybrid.enabled=true", "--baro.search.hybrid.source-hash=fixture-snapshot");

        JsonNode page = search(0, 10);
        assertThat(ids(page)).containsExactly(id(1));
        assertPage(page, 0, 10, 1, 1, false);
    }

    @Test
    @DisplayName("두 순위의 1/(60+순위)를 합산하면 공통 상품은 한 번만 나오고 동점은 ID순이다")
    void fusesFixedRanksWithOneBasedReciprocalsAndIdTieBreaks() throws Exception {
        declareSnapshotModel();
        responseVector = new float[768];
        for (int i = 0; i < responseVector.length; i++) {
            responseVector[i] = i % 2 == 0 ? 1f : -1f;
        }

        // 같은 판매명의 키워드 순위는 갱신일 내림차순인 [70, 60, 50, 40, 30, 20, 10].
        // 벡터 순위는 매번 원문 벡터와 부호가 다른 좌표가 24개씩 늘어나게 만들어 고정한다.
        int[] vectorOrder = {1, 2, 10, 3, 4, 5, 50, 30, 20, 6, 7, 8, 70, 60};
        var bulk = new StringBuilder();
        for (int i = 0; i < vectorOrder.length; i++) {
            int ordinal = vectorOrder[i];
            float[] candidate = responseVector.clone();
            for (int j = 0; j < i * 24; j++) {
                candidate[j] = -candidate[j];
            }
            appendFixture(bulk, ordinal, ordinal >= 10 ? "고등어" : "꽁치", "FISH", 1000, "ON_SALE",
                candidate, "fixture-snapshot");
        }
        appendFixture(bulk, 40, "고등어", "FISH", 1000, "ON_SALE", null, null);
        saveFixtures(bulk);
        startSearch("--baro.search.hybrid.enabled=true", "--baro.search.hybrid.source-hash=fixture-snapshot");

        // 상품 10과 50은 두 검색에서 3위와 7위를 서로 바꿔 차지해 합산 점수가 같다.
        // 한쪽 목록에만 있는 상품 중 3과 40은 모두 4위라서 ID로 정렬한다.
        JsonNode page = search(0, 20);
        assertThat(ids(page)).containsExactly(id(10), id(50), id(70), id(30), id(20), id(60),
            id(1), id(2), id(3), id(40), id(4), id(5), id(6), id(7), id(8));
        assertPage(page, 0, 20, 15, 1, false);

        JsonNode empty = search(0, 10, 1001, 1002, "FISH");
        assertThat(ids(empty)).isEmpty();
        assertPage(empty, 0, 10, 0, 0, false);
    }

    @Test
    @DisplayName("임베딩 429와 헤더·본문 시간 초과마다 한 번만 호출하고 키워드 마지막 페이지와 실패 수를 반환한다")
    void embeddingFailuresPreserveOriginalPageWithoutRetry() throws Exception {
        declareSnapshotModel();
        seedKeywordMatches();
        startSearch("--baro.search.hybrid.enabled=true", "--baro.search.hybrid.source-hash=fixture-snapshot");

        embeddingStatus = 429;
        assertKeywordTail(search("고등어", 5, 10, 1000, 1000, "FISH"));
        assertThat(embeddingCalls.get()).isEqualTo(1);
        assertThat(fallbacks("embedding")).isEqualTo(1);

        embeddingStatus = 200;
        beforeHeaders = new CountDownLatch(1);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(4), () ->
                assertKeywordTail(search("생선", 5, 10, 1000, 1000, "FISH")));
        } finally {
            beforeHeaders.countDown();
            beforeHeaders = null;
        }
        assertThat(embeddingCalls.get()).isEqualTo(2);
        assertThat(fallbacks("embedding")).isEqualTo(2);

        beforeBody = new CountDownLatch(1);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(4), () ->
                assertKeywordTail(search("냉동", 5, 10, 1000, 1000, "FISH")));
        } finally {
            beforeBody.countDown();
            beforeBody = null;
        }
        assertThat(embeddingCalls.get()).isEqualTo(3);
        assertThat(fallbacks("embedding")).isEqualTo(3);
        var calls = application.getBean(MeterRegistry.class).get("baro.search.embedding.calls").counter();
        assertThat(calls.count()).isEqualTo(3);

        // 모델이 요청을 거절한 뒤 같은 검색어로 다시 시도하면 상품명에 없는 단어로도 상품을 찾는다.
        JsonNode recovered = search("고등어", 0, 100, 1000, 1000, "FISH");
        assertThat(ids(recovered)).contains(id(100));
        assertPage(recovered, 0, 100, 51, 1, false);
        assertThat(embeddingCalls.get()).isEqualTo(4);
        assertThat(fallbacks("embedding")).isEqualTo(3);

        for (String malformed : List.of("null", "{\"model\":\"text-embedding-3-small\",\"data\":[null]}")) {
            malformedResponse = malformed;
            assertKeywordTail(search("냉동 고등어 생선", 5, 10, 1000, 1000, "FISH"));
        }
        assertThat(embeddingCalls.get()).isEqualTo(6);
        assertThat(fallbacks("embedding")).isEqualTo(5);
    }

    @Test
    @DisplayName("둘째 페이지에서 벡터 조회만 실패하면 같은 위치의 상품명 검색 결과를 반환한다")
    void secondPageUsesKeywordOffsetWhenVectorSearchFails() throws Exception {
        operations.save(List.of(product(4, "고등어", null), product(3, "고등어", null),
            product(2, "고등어", null), product(1, "고등어", vector(1, 0))));
        declareSnapshotModel();
        markVerified(1);
        refresh();
        startSearch("--baro.search.hybrid.enabled=true", "--baro.search.hybrid.source-hash=fixture-snapshot");
        var repository = spy(new ProductQueryRepository(operations));
        var service = new ProductSearchService(repository);
        service.enableHybridSearch(new HybridSearchService(repository, application.getBean(QueryEmbeddingClient.class),
            application.getBean(MeterRegistry.class), "fixture-snapshot"));
        var request = new ProductSearchRequest("고등어", List.of("FISH"), 1000L, 1000L);

        var first = service.search(request, 0, 2);
        assertThat(first.content()).extracting(ProductSummaryResponse::productId).containsExactly(id(1), id(4));
        long start = System.nanoTime();
        var normal = service.search(request, 1, 2);
        long normalTime = System.nanoTime() - start;
        assertThat(normal.content()).extracting(ProductSummaryResponse::productId).containsExactly(id(3), id(2));

        var failure = new DataAccessResourceFailureException("조회 실패");
        doThrow(failure).doCallRealMethod().when(repository)
            .vectorCandidates(eq(request), anyList(), eq("fixture-snapshot"));
        start = System.nanoTime();
        var fallback = service.search(request, 1, 2);
        long fallbackTime = System.nanoTime() - start;
        System.out.printf("Second page normal=%dns fallback=%dns%n", normalTime, fallbackTime);
        assertThat(fallback.content()).extracting(ProductSummaryResponse::productId).containsExactly(id(2), id(1));
        assertThat(normal.totalElements()).isEqualTo(4);
        assertThat(fallback.totalElements()).isEqualTo(4);
        assertThat(fallback.hasNext()).isFalse();
        assertThat(fallbacks("vector_search")).isEqualTo(1);
        assertThat(embeddingCalls.get()).isEqualTo(1);

        doThrow(failure).when(repository).keywordCandidates(request);
        assertThatThrownBy(() -> service.search(request, 1, 2)).isSameAs(failure);
        assertThat(fallbacks("vector_search")).isEqualTo(1);
    }

    @Test
    @DisplayName("벡터 조회 오류는 키워드로 복구하고 키워드 색인까지 읽을 수 없으면 기존 서버 오류를 반환한다")
    void vectorFailureFallsBackAndKeywordFailureRemainsAnError() throws Exception {
        // 테스트 컨테이너 전용 색인에서 텍스트 검색은 허용하고 kNN은 ES 매핑 오류로 거절한다.
        operations.indexOps(ProductDocument.class).delete();
        var create = new Request("PUT", "/product");
        create.setJsonEntity("""
            {"mappings":{"_meta":{"embedding_model":"text-embedding-3-small"},"properties":{
              "productName":{"type":"text"},"productCategoryCode":{"type":"keyword"},
              "sourceHash":{"type":"keyword"},"status":{"type":"keyword"},"vector":{"type":"keyword"},
              "updatedAt":{"type":"date"},"price":{"type":"long"}}}}
            """);
        elastic.performRequest(create);
        seedKeywordMatches();
        startSearch("--baro.search.hybrid.enabled=true", "--baro.search.hybrid.source-hash=fixture-snapshot");

        assertKeywordTail(search(5, 10));
        assertThat(embeddingCalls.get()).isEqualTo(1);
        assertThat(fallbacks("vector_search")).isEqualTo(1);

        var block = new Request("PUT", "/product/_settings");
        block.setJsonEntity("{\"index.blocks.read\":true}");
        elastic.performRequest(block);
        try {
            var response = mvc.perform(get("/api/v1/search").param("q", "고등어"))
                .andExpect(status().isInternalServerError()).andReturn().getResponse();
            JsonNode error = json.readTree(response.getContentAsByteArray());
            assertThat(error.required("status").intValue()).isEqualTo(500);
            assertThat(error.required("data").isNull()).isTrue();
            assertThat(error.required("message").textValue()).isEqualTo("서버 내부 오류가 발생했습니다");
        } finally {
            block.setJsonEntity("{\"index.blocks.read\":false}");
            elastic.performRequest(block);
        }
    }

    private double fallbacks(String reason) {
        var counter = application.getBean(MeterRegistry.class)
            .find("baro.search.hybrid.fallback").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private void seedKeywordMatches() throws IOException {
        var bulk = new StringBuilder();
        for (int i = 1; i <= 55; i++) {
            appendFixture(bulk, i, "냉동 고등어 생선", "FISH", 1000, "ON_SALE", null, null);
        }
        appendFixture(bulk, 100, "꽁치", "FISH", 1000, "ON_SALE", vector(1, 0), "fixture-snapshot");
        saveFixtures(bulk);
    }

    private static void assertKeywordTail(JsonNode page) {
        assertThat(ids(page)).containsExactly(id(5), id(4), id(3), id(2), id(1));
        assertPage(page, 5, 10, 55, 6, false);
    }

    private void declareSnapshotModel() throws IOException {
        declareSnapshotModel("text-embedding-3-small");
    }

    private void declareSnapshotModel(String model) throws IOException {
        Request mapping = new Request("PUT", "/product/_mapping");
        mapping.setJsonEntity(json.writeValueAsString(Map.of("_meta", Map.of("embedding_model", model))));
        elastic.performRequest(mapping);
    }

    private void appendFixture(StringBuilder bulk, int ordinal, String name, String category, long price,
                               String status, float[] embedding, String sourceHash) throws IOException {
        var doc = json.createObjectNode();
        doc.put("productId", id(ordinal).toString()).put("productName", name)
            .put("productCategoryCode", category).put("productCategoryName", "생선")
            .put("price", price).put("status", status).put("updatedAt", Instant.ofEpochSecond(ordinal).toString());
        if (embedding != null) {
            doc.set("vector", json.valueToTree(embedding));
        }
        if (sourceHash != null) {
            doc.put("sourceHash", sourceHash);
        }
        bulk.append(json.writeValueAsString(Map.of("index", Map.of("_id", id(ordinal).toString())))).append('\n');
        bulk.append(json.writeValueAsString(doc)).append('\n');
    }

    private void saveFixtures(StringBuilder bulk) throws IOException {
        var request = new Request("POST", "/product/_bulk");
        request.setJsonEntity(bulk.toString());
        var response = elastic.performRequest(request);
        try (var input = response.getEntity().getContent()) {
            JsonNode result = json.readTree(input);
            assertThat(result.required("errors").booleanValue()).as("테스트 상품 일괄 색인").isFalse();
        }
        refresh();
    }

    private void startSearch(String... strategy) {
        var args = new ArrayList<>(List.of("--spring.elasticsearch.uris=http://" + address,
            "--spring.kafka.listener.auto-startup=false", "--OPENAI_API_KEY=test-openai-key",
            "--spring.ai.openai.base-url=http://127.0.0.1:" + openAi.getAddress().getPort()));
        args.addAll(List.of(strategy));
        application = new SpringApplicationBuilder(AiApplication.class).web(WebApplicationType.NONE)
            .profiles("prod").run(args.toArray(String[]::new));
        mvc = MockMvcBuilders.standaloneSetup(application.getBean(SearchController.class))
            .setControllerAdvice(new GlobalExceptionHandler()).addPlaceholderValue("api.v1", "/api/v1").build();
    }

    private JsonNode search(int page, int size) throws Exception {
        return search(page, size, 1000, 1000, "FISH");
    }

    private JsonNode search(int page, int size, int min, int max, String... categories) throws Exception {
        return search("고등어", page, size, min, max, categories);
    }

    private JsonNode search(String query, int page, int size, int min, int max, String... categories) throws Exception {
        var request = get("/api/v1/search");
        if (query != null) {
            request.param("q", query);
        }
        var response = mvc.perform(request.param("categories", categories)
            .param("priceMin", Integer.toString(min)).param("priceMax", Integer.toString(max))
            .param("page", Integer.toString(page)).param("size", Integer.toString(size)))
            .andExpect(status().isOk()).andReturn().getResponse();
        JsonNode envelope = json.readTree(response.getContentAsByteArray());
        assertThat(envelope.required("status").intValue()).isEqualTo(200);
        return envelope.required("data");
    }

    private static void assertPage(JsonNode data, int page, int size, int total, int pages, boolean hasNext) {
        assertThat(data.required("page").intValue()).isEqualTo(page);
        assertThat(data.required("size").intValue()).isEqualTo(size);
        assertThat(data.required("totalElements").longValue()).isEqualTo(total);
        assertThat(data.required("totalPages").intValue()).isEqualTo(pages);
        assertThat(data.required("hasNext").booleanValue()).isEqualTo(hasNext);
        assertThat(data.required("hasPrevious").booleanValue()).isEqualTo(page > 0);
        assertThat(data.required("first").booleanValue()).isEqualTo(page == 0);
        assertThat(data.required("last").booleanValue()).isEqualTo(!hasNext);
    }

    private static List<UUID> ids(JsonNode data) {
        var ids = new ArrayList<UUID>();
        data.required("content").forEach(card -> ids.add(UUID.fromString(card.required("productId").textValue())));
        return ids;
    }

    private void markVerified(int ordinal) throws IOException {
        Request update = new Request("POST", "/product/_update/" + id(ordinal));
        update.setJsonEntity(json.writeValueAsString(Map.of("doc", Map.of("sourceHash", "fixture-snapshot"))));
        elastic.performRequest(update);
    }

    private void refresh() {
        operations.indexOps(ProductDocument.class).refresh();
    }

    private static ProductDocument product(int ordinal, String name, float[] vector) {
        return new ProductDocument(id(ordinal), name, null, "FISH", "생선", 1000L,
            "ON_SALE", Instant.ofEpochSecond(ordinal), null, vector);
    }

    private static UUID id(int ordinal) {
        return new UUID(0, ordinal);
    }

    private static float[] vector(float x, float y) {
        float[] value = new float[768];
        value[0] = x;
        value[1] = y;
        return value;
    }
}
