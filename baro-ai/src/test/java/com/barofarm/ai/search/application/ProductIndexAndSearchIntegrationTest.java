package com.barofarm.ai.search.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.barofarm.ai.AiApplication;
import com.barofarm.ai.common.exception.GlobalExceptionHandler;
import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.embedding.application.ProductEmbeddingService;
import com.barofarm.ai.recommend.application.PersonalizedRecommendService;
import com.barofarm.ai.recommend.application.RecipeRecommendService;
import com.barofarm.ai.recommend.application.RecommendationMetrics;
import com.barofarm.ai.recommend.application.SimilarProductRecommendService;
import com.barofarm.ai.recommend.domain.RecipeSource;
import com.barofarm.ai.recommend.infrastructure.elasticsearch.RecipeSourceSearch;
import com.barofarm.ai.recommend.presentation.RecommendationController;
import com.barofarm.ai.search.application.dto.product.ProductAutoCompleteResponse;
import com.barofarm.ai.search.application.dto.product.ProductIndexRequest;
import com.barofarm.ai.search.application.dto.product.ProductSearchRequest;
import com.barofarm.ai.search.application.dto.product.ProductSummaryResponse;
import com.barofarm.ai.search.domain.ProductDocument;
import com.barofarm.ai.search.infrastructure.elasticsearch.ProductSearchRepository;
import com.barofarm.dto.CustomPage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchTemplate;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.convert.ElasticsearchCustomConversions;
import org.springframework.data.elasticsearch.core.convert.MappingElasticsearchConverter;
import org.springframework.data.elasticsearch.core.document.Document;
import org.springframework.data.elasticsearch.core.mapping.SimpleElasticsearchMappingContext;
import org.springframework.data.elasticsearch.core.query.Query;
import org.springframework.data.elasticsearch.repository.support.ElasticsearchRepositoryFactory;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * 실물 Elasticsearch를 띄워 **매핑과 쿼리가 실제로 동작하는지** 확인한다.
 *
 * <p>단위 테스트는 "어떤 메서드를 몇 번 불렀는가"까지만 고정할 수 있다. 여기서 보는 것은 그것으로는
 * 알 수 없는 것들이다 — 상품 문서의 매핑이 실제로 만들어지는지, 한국어 형태소 분석이 걸리는지,
 * 2026-09-08에 별도 인덱스에서 서브필드로 옮긴 자동완성이 정말 접두어를 잡는지, 그리고 벡터 후보
 * 조회의 Painless 스크립트가 문법 오류 없이 도는지.
 *
 * <p>지금까지 이 확인은 사람이 로컬에 서버를 띄워 손으로 했고, 실행하지 못한 항목이 26건 쌓여 있었다
 * (docs/audits/open-items.md A-1). 그중 검색 경로 몫을 이 클래스가 자동으로 대신한다.
 *
 * <p>이미지는 저장소에 이미 있는 {@code docker/local/Dockerfile.es-nori}를 그대로 빌드해 쓴다 —
 * 한국어 형태소 분석기(nori)가 들어 있어야 상품명 매핑이 만들어지기 때문이다. 같은 파일을 로컬 확인
 * 환경과 공유하므로 둘이 어긋날 일이 없다. Docker가 없는 환경에서는 이 클래스만 실패한다.
 */
@Testcontainers
class ProductIndexAndSearchIntegrationTest {

    /** 상품 문서 매핑이 요구하는 임베딩 차원 */
    private static final int VECTOR_DIMENSION = 768;

    private static ElasticsearchContainer elasticsearch;
    private static RestClient restClient;
    private static StaticApplicationContext mappingApplicationContext;
    private static ElasticsearchOperations operations;

    private ProductIndexService indexService;
    private ProductSearchService searchService;
    private ProductAutocompleteService autocompleteService;
    private VectorProductSearchService vectorSearchService;

    @BeforeAll
    static void startElasticsearch() {
        // 이름을 고정해 두면 두 번째 실행부터는 Docker 빌드 캐시가 그대로 쓰인다.
        String image = new ImageFromDockerfile("baro-ai-es-nori-test", false)
            .withDockerfile(Path.of("docker/local/Dockerfile.es-nori"))
            .get();

        elasticsearch = new ElasticsearchContainer(
            DockerImageName.parse(image)
                .asCompatibleSubstituteFor("docker.elastic.co/elasticsearch/elasticsearch"))
            .withEnv("xpack.security.enabled", "false")
            .withEnv("discovery.type", "single-node")
            .withStartupTimeout(Duration.ofMinutes(3))
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m");
        elasticsearch.start();

        restClient = RestClient.builder(HttpHost.create(elasticsearch.getHttpHostAddress())).build();
        ElasticsearchClient client =
            new ElasticsearchClient(new RestClientTransport(restClient, new JacksonJsonpMapper()));

        // 변환기를 Spring Boot가 만드는 것과 같은 순서로 조립한다. 이 단계를 건너뛰고 템플릿만 만들면
        // 매핑 컨텍스트가 UUID를 "값 하나"가 아니라 "필드를 가진 객체"로 보고 그 안을 들여다보려 하는데,
        // JDK 21에서는 java.util 내부 필드에 접근할 수 없어 인덱스를 만드는 첫 호출부터 실패한다.
        ElasticsearchCustomConversions conversions = new ElasticsearchCustomConversions(List.of());
        mappingApplicationContext = new StaticApplicationContext();
        mappingApplicationContext.refresh();
        SimpleElasticsearchMappingContext mappingContext = new SimpleElasticsearchMappingContext();
        mappingContext.setApplicationContext(mappingApplicationContext);
        mappingContext.setSimpleTypeHolder(conversions.getSimpleTypeHolder());
        mappingContext.afterPropertiesSet();

        MappingElasticsearchConverter converter = new MappingElasticsearchConverter(mappingContext);
        converter.setConversions(conversions);
        converter.afterPropertiesSet();

        operations = new ElasticsearchTemplate(client, converter);
    }

    @AfterAll
    static void stopElasticsearch() throws Exception {
        if (mappingApplicationContext != null) {
            mappingApplicationContext.close();
        }
        if (restClient != null) {
            restClient.close();
        }
        if (elasticsearch != null) {
            elasticsearch.stop();
        }
    }

    @BeforeEach
    void setUp() {
        // 테스트마다 인덱스를 지우고 다시 만들어 앞 테스트가 남긴 문서가 섞이지 않게 한다.
        var indexOps = operations.indexOps(ProductDocument.class);
        if (indexOps.exists()) {
            indexOps.delete();
        }
        indexOps.createWithMapping();

        ProductEmbeddingService embeddingService = mock(ProductEmbeddingService.class);
        when(embeddingService.embedProducts(anyList())).thenAnswer(invocation -> {
            List<String> names = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>();
            for (int i = 0; i < names.size(); i++) {
                vectors.add(unitVector(i));
            }
            return vectors;
        });

        // 색인 서비스가 실제로 쓰는 저장소 메서드 둘만 같은 템플릿으로 넘겨 준다. Spring 컨텍스트를 띄우지
        // 않는 이유는 여기서 보려는 것이 빈 배선이 아니라 매핑과 쿼리이기 때문이다.
        indexService = new ProductIndexService(
            templateBackedRepository(), embeddingService, new SimpleMeterRegistry(), mock(ProductIngredientIndexer.class));
        searchService = new ProductSearchService(operations);
        autocompleteService = new ProductAutocompleteService(operations);
        vectorSearchService = new VectorProductSearchService(operations, new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("색인한 상품이 키워드 검색으로 다시 나온다 — 매핑·형태소 분석·상태 필터가 실제로 동작한다")
    void indexedProduct_isFoundByKeywordSearch() {
        indexService.indexProducts(List.of(
            product("유기농 방울토마토 1kg", "ON_SALE"),
            product("제주 감귤 3kg", "ON_SALE"),
            product("품절된 토마토 주스", "SOLD_OUT")));
        refresh();

        CustomPage<ProductSummaryResponse> found =
            searchService.search(new ProductSearchRequest("토마토", null, null, null), 0, 10);

        // 판매 중인 토마토 상품만 나온다 — 품절 상품은 상태 필터에서 빠진다.
        assertThat(found.content()).extracting(ProductSummaryResponse::productName)
            .containsExactly("유기농 방울토마토 1kg");
    }

    @Test
    @DisplayName("자동완성이 상품 인덱스의 접두어 서브필드로 동작한다 — 별도 인덱스 없이도 같은 결과다")
    void autocomplete_matchesPrefixOnMergedIndex() {
        indexService.indexProducts(List.of(
            product("토마토 주스", "ON_SALE"),
            product("토마토 소스", "ON_SALE"),
            product("감귤 주스", "ON_SALE"),
            product("토마토 통조림", "SOLD_OUT")));
        refresh();

        List<ProductAutoCompleteResponse> suggestions = autocompleteService.autocomplete("토마", 10);

        assertThat(suggestions).extracting(ProductAutoCompleteResponse::productName)
            .containsExactlyInAnyOrder("토마토 주스", "토마토 소스");
    }

    @Test
    @DisplayName("벡터 후보 조회가 유사도 순으로 돌아오고, 제외 상품과 벡터 없는 상품은 빠진다")
    void vectorSearch_returnsCandidatesByCosineSimilarity() {
        List<ProductDocument> saved = indexService.indexProducts(List.of(
            product("사과", "ON_SALE"),
            product("배", "ON_SALE"),
            product("포도", "ON_SALE")));
        refresh();

        UUID excluded = saved.get(0).getProductId();

        // 0번 상품과 같은 방향의 벡터로 물어보되 그 상품 자신은 제외한다.
        List<ProductDocument> candidates =
            vectorSearchService.findSimilarProductDocumentsByVector(unitVector(0), 10, List.of(excluded));

        assertThat(candidates).extracting(ProductDocument::getProductId).doesNotContain(excluded);
        assertThat(candidates).hasSize(2);
        // 고르는 쪽이 벡터를 보지 않으므로 후보에는 벡터가 실려 오지 않는다(2026-09-09).
        // 문서당 약 10KB라, 이게 실제로 빠지는지는 실물 ES가 있어야 확인된다.
        assertThat(candidates.get(0).getVector()).isNull();
    }

    @Test
    @DisplayName("늦게 도착한 추출 결과는 판매명이 바뀐 상품을 덮어쓰지 않는다")
    void delayedIngredientResponseCannotOverwriteChangedListing() {
        var doc = rankedProduct("손질 꽁치", "FISH", 0);
        operations.save(doc);
        var gateway = mock(LlmGateway.class);
        var indexer = new ProductIngredientIndexer(operations, gateway, new ObjectMapper());
        when(gateway.call(eq(LlmCallKind.BATCH), any(), eq(ProductIngredientIndexer.Batch.class), any()))
            .thenAnswer(invocation -> {
                operations.update(org.springframework.data.elasticsearch.core.query.UpdateQuery.builder(
                    doc.getProductId().toString()).withDocument(Document.from(Map.of("productName", "고등어",
                        "normalizedIngredientName", "고등어"))).build(), operations.getIndexCoordinatesFor(ProductDocument.class));
                return java.util.Optional.of(new ProductIngredientIndexer.Batch(
                    List.of(new ProductIngredientIndexer.Extracted("0", "꽁치", "꽁치"))));
            });
        indexer.enrich(List.of(doc));
        assertThat(operations.get(doc.getProductId().toString(), ProductDocument.class).getNormalizedIngredientName())
            .isEqualTo("고등어");
    }

    private void storeIngredient(UUID id, String key) {
        operations.update(org.springframework.data.elasticsearch.core.query.UpdateQuery.builder(id.toString())
            .withDocument(Document.from(Map.of("normalizedIngredientName", key))).build(),
            operations.getIndexCoordinatesFor(ProductDocument.class));
    }

    @Test
    @DisplayName("새 쇼핑 분류는 보유와 구매에 같은 재료명을 사용하고 상위 매대에서도 검색된다")
    void shoppingCategoryDrivesRecipeAndParentSearch() throws Exception {
        var id = UUID.randomUUID();
        var request = new ProductIndexRequest(id, "농가 토마토케첩", UUID.randomUUID(), "SAUCE", "소스·드레싱",
            1000L, "ON_SALE", null, null, List.of("GROCERY", "SAUCE"), "GROCERY", true);
        indexService.indexProducts(List.of(request));
        storeIngredient(id, "토마토케첩");
        refresh();
        var candidates = searchService.searchPurchaseCandidates(List.of("토마토케첩", "토마토"), 3);
        assertThat(candidates.getFirst()).extracting(ProductDocument::getProductId).containsExactly(id);
        assertThat(candidates.getLast()).isEmpty();
        assertThat(searchService.search(new ProductSearchRequest(null, List.of("SAUCE"), null, null), 0, 5).content())
            .extracting(ProductSummaryResponse::productId).containsExactly(id);
    }

    /** 구매 후보 점수가 같을 때 일반 쇼핑 검색과 같은 순서인지 확인한다. */
    @Test
    void purchaseCandidatesRespectShoppingTieOrder() {
        var oldest = new UUID(0, 1);
        var middle = new UUID(0, 2);
        var newest = new UUID(0, 3);
        var category = UUID.randomUUID();
        var day = Instant.parse("2026-01-01T00:00:00Z");
        indexService.indexProducts(List.of(
            new ProductIndexRequest(oldest, "새우젓", category, "FISH", "젓갈", 5000L, "ON_SALE", day, null),
            new ProductIndexRequest(middle, "새우젓", category, "FISH", "젓갈", 5000L, "ON_SALE", day.plusSeconds(1), null),
            new ProductIndexRequest(newest, "새우젓", category, "FISH", "젓갈", 5000L, "ON_SALE",
                day.plusSeconds(2), null)));
        List.of(oldest, middle, newest).forEach(id -> storeIngredient(id, "새우젓"));
        refresh();
        assertThat(searchService.search(new ProductSearchRequest("새우젓", null, null, null), 0, 2).content())
            .extracting(ProductSummaryResponse::productId).containsExactly(newest, middle);
        assertThat(searchService.searchPurchaseCandidates(List.of("새우젓"), 2)).singleElement()
            .satisfies(cards -> assertThat(cards).extracting(ProductDocument::getProductId)
                .containsExactly(newest, middle));
    }

    @Test
    @DisplayName("상품 상세는 기준 상품을 제외하고 같은 카테고리의 상위 세 상품을 유사도 순으로 보여준다")
    void similarProductsKeepTopThreeInSearchOrder() {
        ProductDocument source = rankedProduct("기준 사과", "APPLE", 0);
        operations.save(List.of(source, rankedProduct("배", "PEAR", 0), rankedProduct("부사", "APPLE", 2),
            rankedProduct("감홍", "APPLE", 3), rankedProduct("홍로", "APPLE", 1), rankedProduct("후지", "APPLE", 4)));
        refresh();
        var service = similarProductService(operations);

        assertThat(service.recommendSimilarProducts(source.getProductId(), 10))
            .extracting(ProductSummaryResponse::productName)
            .containsExactly("홍로", "부사", "감홍");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void similarProductsUseRequestedSearchSize(int topK) {
        ProductDocument source = rankedProduct("기준 사과", "APPLE", 0);
        ProductDocument candidate = rankedProduct("홍로", "APPLE", 1);
        operations.save(List.of(source, candidate, rankedProduct("배", "PEAR", 0)));
        refresh();
        var observedOperations = spy(operations);
        var service = similarProductService(observedOperations);

        assertThat(service.recommendSimilarProducts(source.getProductId(), topK))
            .extracting(ProductSummaryResponse::productId).containsExactly(candidate.getProductId());
        var query = ArgumentCaptor.forClass(Query.class);
        verify(observedOperations).search(query.capture(), eq(ProductDocument.class));
        assertThat(query.getValue().getPageable().getPageSize()).isEqualTo(topK);
    }

    /** 정상적인 빈 추천과 Elasticsearch 조회 실패가 API에서 구별되는지 확인한다. */
    @Test
    void similarProductApiDistinguishesEmptyResultsFromSearchFailures() throws Exception {
        var source = rankedProduct("기준 사과", "APPLE", 0);
        var noVector = new ProductDocument(UUID.randomUUID(), "새 사과", null, "APPLE", "사과", 1000L,
            "ON_SALE", Instant.now(), null, null);
        var noCategory = rankedProduct("구분 미정", null, 1);
        var blankCategory = rankedProduct("분류 확인 중", " ", 1);
        operations.save(List.of(source, noVector, noCategory, blankCategory, rankedProduct("배", "PEAR", 0)));
        refresh();
        var searchOperations = spy(operations);
        var controller = new RecommendationController(mock(PersonalizedRecommendService.class),
            mock(RecipeRecommendService.class), similarProductService(searchOperations));
        var mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler())
            .addPlaceholderValue("api.v1", "/api/v1").build();
        String route = "/api/v1/recommendations/similar/{id}";

        for (UUID id : List.of(UUID.randomUUID(), noVector.getProductId(), source.getProductId(),
            noCategory.getProductId(), blankCategory.getProductId())) {
            mvc.perform(get(route, id)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        }
        mvc.perform(get(route, source.getProductId()).param("topK", "51")).andExpect(status().isBadRequest());

        doThrow(new IllegalStateException("검색 연결 실패")).when(searchOperations)
            .search(any(Query.class), eq(ProductDocument.class));
        mvc.perform(get(route, source.getProductId())).andExpect(status().isServiceUnavailable());
    }

    private SimilarProductRecommendService similarProductService(ElasticsearchOperations searchOperations) {
        var repository = new ElasticsearchRepositoryFactory(operations).getRepository(ProductSearchRepository.class);
        var registry = new SimpleMeterRegistry();
        return new SimilarProductRecommendService(repository, new VectorProductSearchService(searchOperations, registry),
            new RecommendationMetrics(registry));
    }

    private static ProductDocument rankedProduct(String name, String category, int secondCoordinate) {
        float[] vector = unitVector(0);
        vector[1] = secondCoordinate;
        return new ProductDocument(UUID.randomUUID(), name, null, category, category, 1000L,
            "ON_SALE", Instant.now(), null, vector);
    }

    @Test
    @DisplayName("구매 후보는 판매 식품 중 원상품명이 맞는 상품을 찾고 비식품은 후보 개수에서 제외한다")
    void purchaseCandidatesSearchFoodProductTitles() {
        var saved = indexService.indexProducts(List.of(
            new ProductIndexRequest(UUID.randomUUID(), "새우젓", UUID.randomUUID(), "FLOWER", "생화",
                3000L, "ON_SALE", Instant.now(), null),
            new ProductIndexRequest(UUID.randomUUID(), "새우젓", UUID.randomUUID(), "FISH", "젓갈",
                3000L, "SOLD_OUT", Instant.now(), null),
            new ProductIndexRequest(UUID.randomUUID(), "[강경] 저염 새우젓 500g", UUID.randomUUID(), "FISH", "젓갈",
                5000L, "ON_SALE", Instant.now(), null)));
        storeIngredient(saved.get(1).getProductId(), "새우젓");
        storeIngredient(saved.get(2).getProductId(), "새우젓");
        refresh();

        assertThat(searchService.searchPurchaseCandidates(List.of("새우젓"), 1))
            .singleElement()
            .satisfies(products -> assertThat(products)
                .extracting(ProductDocument::getProductName)
                .containsExactly("[강경] 저염 새우젓 500g"));
    }

    @Test
    @DisplayName("레시피는 재료 종류 수로 정렬하고, 제외 재료를 적용한 뒤 전체에서 세 편까지 고른다")
    void recipeSourcesRankDistinctTermsAndExcludeBeforeLimiting() throws IOException {
        var indexOps = freshRecipeIndex();
        indexOps.putMapping(Document.parse("""
            {"properties":{"recipeId":{"type":"keyword"}, "ingredientKeys":{"type":"keyword"},
                           "stepIngredientKeys":{"type":"keyword"}, "normalizationVersion":{"type":"keyword"},
                           "title":{"type":"text","analyzer":"nori"},
                           "ingredientsText":{"type":"text","analyzer":"nori"},
                           "steps":{"type":"text","analyzer":"nori"}}}
            """));
        var a = recipe("A", "감자 요리", "소금 1g", "소금");
        var noServings = new RecipeSource("0", "고구마 요리", "고구마 200g", List.of("끓인다."),
            "https://example.org/recipes/0", "테스트 출처", "mfds", "02", 1, null, null, "ko-v2",
            List.of("고구마"), List.of(),
            List.of(new RecipeSource.Evidence("고구마", "고구마 200g", "INGREDIENT")), List.of());
        var onionInStep = new RecipeSource("1", "감자 요리", "감자 100g", List.of("양파를 다진다."),
            "https://example.org/recipes/1", "테스트 출처", "mfds", "02", 2, null, null, "ko-v2",
            List.of("감자"), List.of("양파"),
            List.of(new RecipeSource.Evidence("감자", "감자 100g", "INGREDIENT")),
            List.of(new RecipeSource.StepEvidence(1, "양파", "양파")));
        operations.save(List.of(noServings, onionInStep, a, recipe("B", "감자 요리", "감자 100g", "감자"),
            recipe("C", "구이", "감자 50g", "감자"), recipe("D", "찜", "감자 150g", "감자"),
            recipe("02", "배추 두부 요리", "배추 200g", "배추"), recipe("W", "곁들임", "배추 10g, 두부 30g", "배추", "두부"),
            recipe("X", "양파 요리", "감자 100g, 양파 1개", "감자", "양파"),
            recipe("Y", "양파 요리", "감자 100g, 양파 1개", "감자", "양파"),
            recipe("Z", "양파 요리", "감자 100g, 양파 1개", "감자", "양파")));
        indexOps.refresh();
        operations.save(List.of(recipe("corn-1", "케이크", "옥수수전분 1작은술", "옥수수전분"),
            recipe("corn-2", "국", "옥수수전분 10g", "옥수수전분"), recipe("corn-3", "탕", "옥수수전분 30g", "옥수수전분"),
            recipe("corn-4", "해삼탕", "옥수수알 30g", "옥수수"), recipe("corn-5", "샐러드", "옥수수 100g", "옥수수")));
        indexOps.refresh();
        // 적합 원문이 첫 검색 페이지보다 뒤에 있어도 원문 ID 순서대로 찾는다.
        operations.save(java.util.stream.IntStream.range(0, 25)
            .mapToObj(i -> recipe("corn-0-" + i, "소스", "옥수수전분 5g", "옥수수전분")).toList());
        indexOps.refresh();
        var sources = new RecipeSourceSearch(operations);

        assertThat(sources.search(List.of("옥수수"), List.of()))
            .extracting(RecipeSource::recipeId).containsExactly("corn-4", "corn-5");

        assertThat(sources.search(List.of("감자", " 감자 ", "양파"), List.of()))
            .extracting(RecipeSource::recipeId).containsExactly("X", "Y", "Z");
        assertThat(sources.search(List.of("감자", "양파"), List.of("양파")))
            .extracting(RecipeSource::recipeId).containsExactly("B", "C", "D");
        assertThat(sources.search(List.of("감자", " 감자 ", "고구마"), List.of()))
            .extracting(RecipeSource::recipeId).containsExactly("0", "1", "B");
        assertThat(sources.search(List.of("배추", "두부"), List.of()))
            .extracting(RecipeSource::recipeId).containsExactly("W", "02");
        assertThat(sources.search(List.of("배추"), List.of(), List.of("두부")))
            .extracting(RecipeSource::recipeId).containsExactly("W");
        assertThat(sources.search(List.of("감자"), List.of(), List.of("두부"))).isEmpty();
        assertThat(sources.search(List.of("미나리"), List.of())).isEmpty();
        assertThat(sources.search(List.of("양파"), List.of("양파"))).isEmpty();
        assertThat(sources.search(List.of("감자", "양파"), List.of(), List.of(), "X"))
            .extracting(RecipeSource::recipeId).containsExactly("Y", "Z", "1");
        assertThat(sources.search(List.of("감자", "양파"), List.of("양파"), List.of("감자"), "B"))
            .extracting(RecipeSource::recipeId).containsExactly("C", "D");
        assertThat(sources.findById("A")).contains(a);
        assertThat(sources.findById("0")).contains(noServings);
        assertThat(sources.findById("없는-ID")).isEmpty();

        // 같은 원물 제외 조건에서 전분만 쓰는 정상 후보는 남고, 원물을 쓰는 후보는 빠져야 한다.
        indexOps.putMapping(Document.parse("""
            {"properties":{"ingredientKeys":{"type":"keyword"},"stepIngredientKeys":{"type":"keyword"},
                           "normalizationVersion":{"type":"keyword"}}}
            """));
        writeNormalizedRecipe("starch", "감자 1개, 옥수수전분 1큰술", "옥수수전분을 푼다.",
            List.of("감자", "옥수수전분"), "옥수수전분");
        writeNormalizedRecipe("kernel", "감자 1개, 강원도찰옥수수 알 80g", "옥수수 알을 넣는다.",
            List.of("감자", "옥수수"), "옥수수");
        writeNormalizedRecipe("step-only", "감자 1개, 옥수수전분 1큰술", "옥수수 알을 넣는다.",
            List.of("감자", "옥수수전분"), "옥수수");
        indexOps.refresh();
        assertThat(sources.search(List.of("감자"), List.of("옥수수"), List.of("옥수수전분")))
            .extracting(RecipeSource::recipeId).containsExactly("starch");
        assertThat(sources.search(List.of("감자"), List.of("옥수수", "옥수수전분"), List.of("옥수수전분")))
            .isEmpty();
    }

    @Test
    @DisplayName("토마토와 케첩은 보유·필수·제외 검색에서 각각의 검색명으로 판정한다")
    void tomatoAndKetchupHaveDistinctKeysForOwnershipRequirementsAndExclusions() throws IOException {
        var indexOps = freshRecipeIndex();
        indexOps.putMapping(Document.parse("""
            {"properties":{"recipeId":{"type":"keyword"},"ingredientKeys":{"type":"keyword"},
                           "stepIngredientKeys":{"type":"keyword"},
                           "normalizationVersion":{"type":"keyword"}}}
            """));
        var ingredients = Map.of("ketchup", "토마토케첩", "fresh", "토마토");
        for (var ingredient : ingredients.entrySet()) {
            String id = ingredient.getKey();
            String key = ingredient.getValue();
            String ingredientQuote = key + " 10g";
            var request = new org.elasticsearch.client.Request("PUT", "/recipe/_doc/" + id);
            request.setJsonEntity(new ObjectMapper().writeValueAsString(Map.of(
                "sourceRow", 1, "recipeId", id, "title", key + " 또띠아", "ingredientsText", "또띠아 1장, " + ingredientQuote,
                "steps", List.of("팬에서 익힌다."), "normalizationVersion", "ko-v2",
                "ingredientKeys", List.of("또띠아", key), "ingredientEvidence", List.of(
                    Map.of("key", "또띠아", "quote", "또띠아 1장"), Map.of("key", key, "quote", ingredientQuote)))));
            restClient.performRequest(request);
        }
        var stepOnly = new org.elasticsearch.client.Request("PUT", "/recipe/_doc/garlic");
        stepOnly.setJsonEntity("""
            {"sourceRow":1,"recipeId":"garlic","title":"또띠아 구이","ingredientsText":"또띠아 1장",
             "steps":["다진 마늘을 넣고 익힌다."],"normalizationVersion":"ko-v2",
             "ingredientKeys":["또띠아"],"ingredientEvidence":[{"key":"또띠아","quote":"또띠아 1장"}],
             "stepIngredientKeys":["마늘"],"stepIngredientEvidence":[{"stepNumber":1,"key":"마늘","quote":"다진 마늘"}]}
            """);
        restClient.performRequest(stepOnly);
        indexOps.refresh();
        var sources = new RecipeSourceSearch(operations);
        assertThat(sources.search(List.of("토마토"), List.of()))
            .extracting(RecipeSource::recipeId).containsExactly("fresh");
        assertThat(sources.search(List.of("또띠아"), List.of(), List.of("토마토")))
            .extracting(RecipeSource::recipeId).containsExactly("fresh");
        assertThat(sources.search(List.of("또띠아"), List.of("토마토")))
            .extracting(RecipeSource::recipeId).containsExactlyInAnyOrder("garlic", "ketchup");
        assertThat(sources.search(List.of("또띠아"), List.of("토마토케첩")))
            .extracting(RecipeSource::recipeId).containsExactlyInAnyOrder("garlic", "fresh");
        assertThat(sources.search(List.of("또띠아"), List.of("마늘")))
            .extracting(RecipeSource::recipeId).containsExactlyInAnyOrder("fresh", "ketchup");
    }

    @Test
    @DisplayName("서로 다른 정규화 이름은 정확 일치 검색에서 연결하지 않는다")
    void exactNamesKeepSynonymsSeparateUntilEvaluated() throws IOException {
        var index = freshRecipeIndex();
        index.putMapping(Document.parse("""
            {"properties":{"recipeId":{"type":"keyword"},"ingredientKeys":{"type":"keyword"},
                           "stepIngredientKeys":{"type":"keyword"}}}
            """));
        writeNormalizedRecipe("fish", "넙치 1마리, 물 10ml", "넙치를 익힌다.", List.of("넙치", "물"), "넙치");
        index.refresh();

        var sources = new RecipeSourceSearch(operations);
        assertThat(sources.search(List.of("넙치"), List.of())).extracting(RecipeSource::recipeId).containsExactly("fish");
        assertThat(sources.search(List.of("광어"), List.of())).isEmpty();
    }

    @Test
    @DisplayName("같은 생선 매대에서도 꽁치와 연어는 각각의 레시피와 구매 상품으로만 연결된다")
    void sameShelfProductsFindDistinctRecipeAndPurchaseIds() {
        var saury = rankedProduct("손질 꽁치 3마리", "FISH", 0);
        var salmon = rankedProduct("연어 필렛", "FISH", 0);
        operations.save(List.of(saury, salmon));
        storeIngredient(saury.getProductId(), "꽁치");
        storeIngredient(salmon.getProductId(), "연어");
        refresh();
        var recipes = freshRecipeIndex();
        recipes.putMapping(Document.parse("""
            {"properties":{"recipeId":{"type":"keyword"},"ingredientKeys":{"type":"keyword"}}}
            """));
        operations.save(List.of(recipe("saury", "꽁치구이", "꽁치 2마리", "꽁치"),
            recipe("salmon", "연어구이", "연어 200g", "연어")));
        recipes.refresh();

        var terms = List.of("꽁치", "연어");
        var sources = new RecipeSourceSearch(operations);
        var cards = searchService.searchPurchaseCandidates(terms, 3);
        assertThat(sources.search(List.of("꽁치"), List.of())).extracting(RecipeSource::recipeId).containsExactly("saury");
        assertThat(sources.search(List.of("연어"), List.of())).extracting(RecipeSource::recipeId).containsExactly("salmon");
        assertThat(cards.get(0)).extracting(ProductDocument::getProductId).containsExactly(saury.getProductId());
        assertThat(cards.get(1)).extracting(ProductDocument::getProductId).containsExactly(salmon.getProductId());
    }

    @Test
    @DisplayName("감자 검색은 감자깡과 옛 분류 값만 있는 상품을 구매 후보로 보내지 않는다")
    void potatoSearchRejectsPotatoSnackAndLegacyCategoryValue() {
        var potato = rankedProduct("수미감자 1kg", "VEGETABLE", 0);
        var snack = rankedProduct("감자깡", "SNACK", 0);
        var legacy = rankedProduct("감자 혼합세트", "VEGETABLE", 0);
        operations.save(List.of(potato, snack, legacy));
        storeIngredient(potato.getProductId(), "감자");
        storeIngredient(snack.getProductId(), "감자과자");
        operations.update(org.springframework.data.elasticsearch.core.query.UpdateQuery.builder(legacy.getProductId().toString())
            .withDocument(Document.from(Map.of("recipeIngredientName", "감자"))).build(),
            operations.getIndexCoordinatesFor(ProductDocument.class));
        refresh();

        assertThat(searchService.searchPurchaseCandidates(List.of("감자"), 3)).singleElement().satisfies(cards ->
            assertThat(cards).extracting(ProductDocument::getProductId).containsExactly(potato.getProductId()));
    }

    @Nested
    @DisplayName("게시된 재료명 사전을 사용하는 장바구니 추천")
    class PublishedIngredientAliases extends IngredientAliasRecommendationCases {
        PublishedIngredientAliases() {
            super(ProductIndexAndSearchIntegrationTest.operations);
        }

        @BeforeEach
        void prepareRecipeIndex() {
            var index = freshRecipeIndex();
            index.putMapping(Document.parse("""
                {"properties":{"recipeId":{"type":"keyword"},"ingredientKeys":{"type":"keyword"},
                 "stepIngredientKeys":{"type":"keyword"}}}
                """));
        }
    }

    private org.springframework.data.elasticsearch.core.IndexOperations freshRecipeIndex() {
        var indexOps = operations.indexOps(RecipeSource.class);
        if (indexOps.exists()) {
            indexOps.delete();
        }
        indexOps.create();
        return indexOps;
    }

    private void writeNormalizedRecipe(String id, String text, String step, List<String> keys, String stepKey)
        throws IOException {
        var request = new org.elasticsearch.client.Request("PUT", "/recipe/_doc/" + id);
        request.setJsonEntity(new ObjectMapper().writeValueAsString(Map.of(
            "recipeId", id, "title", id, "ingredientsText", text, "steps", List.of(step),
            "ingredientKeys", keys, "stepIngredientKeys", List.of(stepKey), "normalizationVersion", "ko-v1",
            "ingredientEvidence", List.of(Map.of("key", keys.get(0), "quote", text.split(", ")[0]),
                                          Map.of("key", keys.get(1), "quote", text.split(", ")[1])), "sourceRow", 1)));
        restClient.performRequest(request);
    }

    @Test
    @DisplayName("OpenAI 상품 임베딩을 공통 product 인덱스에서 읽고 쓴다")
    void openAiIndexesAndReadsCanonicalProducts() throws Exception {
        ProductIndexRequest existing = product("기존 배", "ON_SALE");
        ProductIndexRequest candidate = product("개발 사과", "ON_SALE");
        indexService.indexProducts(List.of(existing));
        assertThat(operations.get(existing.productId().toString(), ProductDocument.class)).isNotNull();

        ObjectMapper mapper = new ObjectMapper();
        AtomicReference<JsonNode> externalRequest = new AtomicReference<>();
        HttpServer openAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        openAi.createContext("/v1/embeddings", exchange -> {
            try {
                externalRequest.set(mapper.readTree(exchange.getRequestBody()));
                byte[] response = mapper.writeValueAsBytes(Map.of(
                    "object", "list",
                    "model", "text-embedding-3-small",
                    "data", List.of(Map.of("object", "embedding", "index", 0, "embedding", unitVector(0))),
                    "usage", Map.of("prompt_tokens", 3, "total_tokens", 3)));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        openAi.start();

        try (var context = startOpenAiProfile(openAi)) {
            var devOperations = context.getBean(ElasticsearchOperations.class);
            assertThat(devOperations.get(existing.productId().toString(), ProductDocument.class))
                .as("기존 상품도 product에서 조회한다")
                .isNotNull();

            context.getBean(ProductIndexService.class).indexProducts(List.of(candidate));

            var indexed = devOperations.get(candidate.productId().toString(), ProductDocument.class);
            assertThat(indexed).isNotNull();
            assertThat(indexed.getVector()).hasSize(768).containsExactly(unitVector(0));
            assertThat(operations.get(candidate.productId().toString(), ProductDocument.class)).isNotNull();
            assertThat(context.getBean(EmbeddingModel.class)).isInstanceOf(org.springframework.ai.openai.OpenAiEmbeddingModel.class);

            JsonNode request = externalRequest.get();
            assertThat(request).isNotNull();
            assertThat(request.path("model").asText()).isEqualTo("text-embedding-3-small");
            assertThat(request.path("dimensions").asInt()).isEqualTo(768);
            assertThat(request.path("input").path(0).asText()).isEqualTo("개발 사과");
        } finally {
            openAi.stop(0);
        }
    }

    private static ConfigurableApplicationContext startOpenAiProfile(HttpServer openAi) {
        return new SpringApplicationBuilder(AiApplication.class)
            .web(WebApplicationType.NONE)
            .profiles("prod")
            .run(
                "--spring.elasticsearch.uris=http://" + elasticsearch.getHttpHostAddress(),
                "--spring.kafka.listener.auto-startup=false",
                "--spring.ai.openai.base-url=http://127.0.0.1:" + openAi.getAddress().getPort(),
                "--OPENAI_API_KEY=test-openai-key");
    }

    private record OpenAiAnswer(String text) { }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class OpenAiChat {

        private final ObjectMapper mapper = new ObjectMapper();
        private final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
        private final AtomicReference<JsonNode> structuredRequest = new AtomicReference<>();
        private final CountDownLatch releaseSlowResponse = new CountDownLatch(1);

        private HttpServer openAi;
        private ConfigurableApplicationContext context;
        private LlmGateway gateway;

        @BeforeAll
        void startChatStub() throws IOException {
            openAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            openAi.createContext("/v1/chat/completions", this::respond);
            openAi.start();
            context = startOpenAiProfile(openAi);
            gateway = context.getBean(LlmGateway.class);
            assertThat(context.getBean(org.springframework.ai.chat.client.ChatClient.class))
                .as("리뷰 요약의 기본 클라이언트는 OpenAI 배치 정책을 사용한다")
                .isSameAs(context.getBean("recommendationBatchChatClient"));
        }

        @AfterAll
        void stopChatStub() {
            releaseSlowResponse.countDown();
            if (context != null) {
                context.close();
            }
            if (openAi != null) {
                openAi.stop(0);
            }
        }

        @Test
        @DisplayName("OpenAI 개발 프로필의 구조화 응답은 기존 DTO로 파싱된다")
        void parsesStructuredOutput() {
            assertThat(gateway.call(LlmCallKind.INTERACTIVE, "structured", OpenAiAnswer.class, null))
                .contains(new OpenAiAnswer("사과"));

            JsonNode request = structuredRequest.get();
            assertThat(request.path("model").asText()).isEqualTo("gpt-6-luna");
            assertThat(request.path("reasoning_effort").asText()).isEqualTo("none");
            JsonNode responseFormat = request.path("response_format");
            assertThat(responseFormat.path("type").asText()).isEqualTo("json_schema");
            assertThat(responseFormat.path("json_schema").path("schema").path("properties").has("text")).isTrue();
        }

        @Test
        @DisplayName("요청 경로에서 429가 오면 한 번만 보내고 빈 결과로 끝난다")
        void interactiveRateLimitDoesNotRetry() {
            assertThat(gateway.call(LlmCallKind.INTERACTIVE, "rate-limited", OpenAiAnswer.class, null)).isEmpty();
            assertThat(attempts.get("rate-limited")).hasValue(1);
        }

        @Test
        @DisplayName("요청 경로에서 응답이 지연되면 3초 제한으로 빈 결과를 반환한다")
        void interactiveRequestTimesOut() {
            try {
                // 3초 통신 제한에 테스트 머신의 스케줄링 여유 1초를 더한다.
                assertThat(assertTimeoutPreemptively(Duration.ofSeconds(4),
                    () -> gateway.call(LlmCallKind.INTERACTIVE, "slow", OpenAiAnswer.class, null))).isEmpty();
                assertThat(attempts.get("slow")).hasValue(1);
            } finally {
                releaseSlowResponse.countDown();
            }
        }

        @Test
        @DisplayName("배치 경로에서 서버 오류가 계속되면 세 번 시도한 뒤 빈 결과로 끝난다")
        void batchServerErrorExhaustsRetries() {
            assertThat(gateway.call(LlmCallKind.BATCH, "server-error", OpenAiAnswer.class, 0.0)).isEmpty();
            assertThat(attempts.get("server-error")).hasValue(3);
        }

        private void respond(HttpExchange exchange) throws IOException {
            try {
                JsonNode request = mapper.readTree(exchange.getRequestBody());
                JsonNode messages = request.path("messages");
                String probe = messages.path(messages.size() - 1).path("content").asText();
                attempts.computeIfAbsent(probe, ignored -> new AtomicInteger()).incrementAndGet();

                switch (probe) {
                    case "structured" -> {
                        structuredRequest.set(request);
                        sendJson(exchange, 200, """
                            {
                              "id": "chatcmpl-test", "object": "chat.completion", "created": 1,
                              "model": "gpt-6-luna", "choices": [{
                                "index": 0, "finish_reason": "stop",
                                "message": {"role": "assistant", "content": "{\\"text\\":\\"사과\\"}"}
                              }]
                            }
                            """);
                    }
                    case "rate-limited" -> sendJson(exchange, 429, """
                        {"error":{"message":"rate limited","type":"rate_limit_error","code":"rate_limit_exceeded"}}
                        """);
                    case "server-error" -> sendJson(exchange, 500, """
                        {"error":{"message":"unavailable","type":"server_error","code":"server_error"}}
                        """);
                    case "slow" -> {
                        try {
                            releaseSlowResponse.await(8, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    default -> sendJson(exchange, 400, """
                        {"error":{"message":"unknown test prompt","type":"invalid_request_error"}}
                        """);
                }
            } finally {
                exchange.close();
            }
        }

        private void sendJson(HttpExchange exchange, int status, String json) throws IOException {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    /** 상품 문서와 별개인 테스트 컨테이너 레시피 색인에 원문을 넣는다. */
    private static RecipeSource recipe(String id, String title, String ingredientsText, String... keys) {
        return new RecipeSource(id, title, ingredientsText, List.of("재료를 씻는다.", "끓인다."),
            "https://example.org/recipes/" + id, "테스트 출처", "forest", "01", 1, 2, "조리 팁",
            "ko-v2", List.of(keys), List.of(), List.of(), List.of());
    }

    private void refresh() {
        operations.indexOps(ProductDocument.class).refresh();
    }

    private static ProductIndexRequest product(String name, String status) {
        return new ProductIndexRequest(
            UUID.randomUUID(), name, UUID.randomUUID(), "AGRI_X", "과일", 1000L, status, Instant.now(), null);
    }

    /**
     * 색인 서비스가 부르는 저장소 메서드({@code saveAll}·{@code findAllById})만 실물 템플릿으로 넘겨 준다.
     * 나머지는 이 테스트가 부르지 않으므로 mock 기본 동작 그대로 둔다.
     */
    private static ProductSearchRepository templateBackedRepository() {
        ProductSearchRepository repository = mock(ProductSearchRepository.class);

        when(repository.saveAll(anyIterable())).thenAnswer(invocation -> {
            List<ProductDocument> documents = new ArrayList<>();
            invocation.<Iterable<ProductDocument>>getArgument(0).forEach(documents::add);
            operations.save(documents);
            return documents;
        });

        when(repository.findAllById(anyIterable())).thenAnswer(invocation -> {
            List<ProductDocument> found = new ArrayList<>();
            invocation.<Iterable<UUID>>getArgument(0).forEach(id -> {
                ProductDocument document = operations.get(id.toString(), ProductDocument.class);
                if (document != null) {
                    found.add(document);
                }
            });
            return found;
        });

        return repository;
    }

    /** 축 하나만 1인 단위 벡터. 서로 직교라 유사도 순서를 예측할 수 있다. */
    private static float[] unitVector(int axis) {
        float[] vector = new float[VECTOR_DIMENSION];
        vector[axis % VECTOR_DIMENSION] = 1f;
        return vector;
    }

}
