package com.barofarm.ai.search.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.client.CartClient;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.CartInfo;
import com.barofarm.ai.recipe.dto.CartItemInfo;
import com.barofarm.ai.recipe.dto.RecipeRecommendReason;
import com.barofarm.ai.recipe.dto.RecipeRequest;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.barofarm.ai.recipe.schema.RecipeChoice.Status;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import com.barofarm.ai.recipe.schema.SourceSelection;
import com.barofarm.ai.recipe.service.RecipeAiService;
import com.barofarm.ai.recipe.service.RecipeRecommendService;
import com.barofarm.ai.recipe.service.RecommendationMetrics;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSummaryResponse;
import com.barofarm.ai.search.repository.ProductQueryRepository;
import com.barofarm.dto.ResponseDto;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;

/** 상품 검색 통합 테스트의 Elasticsearch에 재료와 원문을 색인해 추천 응답을 검증한다. */
abstract class IngredientAliasRecommendationCases {
    private final UUID user = UUID.randomUUID();
    private final CartClient cart = mock(CartClient.class, org.mockito.Mockito.CALLS_REAL_METHODS);
    private final LlmGateway gateway = mock(LlmGateway.class);
    private final java.util.Map<String, IngredientAliases.ProductProof> approved = new java.util.HashMap<>();
    private final java.util.Set<String> deferred = new java.util.HashSet<>();

    private IngredientAliases snapshot() {
        return IngredientAliases.published(1L, 3, List.of(List.of("계란", "달걀"), List.of("넙치", "광어")),
            deferred, approved);
    }
    private final ElasticsearchOperations operations;
    private final RecipeRecommendService recommender;

    IngredientAliasRecommendationCases(ElasticsearchOperations operations) {
        this.operations = operations;
        recommender = new RecipeRecommendService(cart, new ProductSearchService(new ProductQueryRepository(operations)),
            new RecipeAiService(gateway, "test"), new RecipeRepository(operations),
            new RecommendationMetrics(new SimpleMeterRegistry()), this::snapshot);
    }

    @ParameterizedTest
    @CsvSource({"광어,우럭", "감자,감자과자", "옥수수,옥수수전분", "달걀,메추리알"})
    @DisplayName("다른 어종과 가공품은 후보나 구매 카드로 연결되지 않는다")
    void rejectsDifferentIngredient(String cartKey, String recipeKey) {
        basket(productInIndex(cartKey, cartKey, "식품"));
        publish("different", "준비한다.", "", evidence(recipeKey, recipeKey + " 1개"));

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.NO_RECIPE_MATCH);
        assertThat(result.ingredientMatches()).isEmpty();
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("계란만 담으면 달걀 원문을 찾고 실제 계란 상품을 보유로 표시한다")
    void eggInCartFindsAlternateSpellingAndKeepsItsActualId() {
        var egg = productInIndex("계란 10구", "계란", "달걀·알류");
        basket(egg);
        var soup = publish("soup", "달걀을 풀어 끓인다.", "달걀", evidence("달걀", "달걀 1개"));
        choose(soup);

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.source().recipeId()).isEqualTo("soup");
        assertThat(result.ingredientMatches()).singleElement().satisfies(match -> {
            assertThat(match.sourceText()).isEqualTo("달걀 1개");
            assertThat(match.cartId()).isEqualTo(egg.getProductId().toString());
            assertThat(match.state()).isEqualTo("IN_CART");
        });
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("계란과 달걀을 함께 담아도 한 그룹만 일치한 원문이 두 그룹 일치한 원문을 밀어내지 않는다")
    void duplicateEggSpellingsCannotCrowdTwoGroupsOutOfTopThree() {
        var egg = productInIndex("계란 10구", "계란", "달걀·알류");
        var otherEgg = productInIndex("달걀 6구", "달걀", "달걀·알류");
        var garlic = productInIndex("마늘 1망", "마늘", "채소·버섯");
        var potato = productInIndex("감자 1kg", "감자", "채소·버섯");
        basket(egg, otherEgg, garlic, potato);
        for (String id : List.of("A", "B", "C")) {
            publish(id, "알을 익힌다.", "", evidence("계란", "계란 1개"), evidence("달걀", "달걀 1개"));
        }
        var twoGroups = publish("Z", "마늘과 감자를 익힌다.", "마늘",
            evidence("마늘", "마늘 1쪽"), evidence("감자", "감자 1개"));
        choose(twoGroups);

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.source().recipeId()).isEqualTo("Z");
    }

    @Test
    @DisplayName("달걀이 부족하면 계란과 달걀 판매 상품만 원문 재료 하나의 카드로 반환한다")
    void missingEggReturnsBothSpellingsInOneCard() {
        var garlic = productInIndex("마늘 1망", "마늘", "채소·버섯");
        var egg = productInIndex("계란 10구", "계란", "달걀·알류");
        var otherEgg = productInIndex("달걀 6구", "달걀", "달걀·알류");
        productInIndex("계란과자 1봉", "계란과자", "과자");
        basket(garlic);
        var soup = publish("soup", "마늘과 달걀을 끓인다.", "달걀",
            evidence("마늘", "마늘 1쪽"), evidence("달걀", "달걀 1개"));
        choose(soup);

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.missingRecommendations()).singleElement().satisfies(card -> {
            assertThat(card.ingredientName()).isEqualTo("달걀 1개");
            assertThat(card.products()).extracting(ProductSummaryResponse::productId)
                .containsExactlyInAnyOrder(egg.getProductId(), otherEgg.getProductId());
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("현재 원문의 재료표나 단계에만 달걀이 있어도 계란을 빼 달라면 그 원문을 반환하지 않는다")
    void recommendationChecksExcludedGroupInTableAndSteps(boolean eggInTable) {
        var garlic = productInIndex("마늘 1망", "마늘", "채소·버섯");
        basket(garlic);
        var source = eggInTable
            ? publish("soup", "마늘을 끓인다.", "마늘", evidence("마늘", "마늘 1쪽"), evidence("달걀", "달걀 1개"))
            : publish("soup", "달걀을 풀어 넣는다.", "달걀", evidence("마늘", "마늘 1쪽"));
        choose(source);
        assertThat(recommender.recommend(user, request).reason())
            .isEqualTo(RecipeRecommendReason.OK);
        conditions(Intent.RECOMMEND, List.of("계란"), List.of(), List.of());

        var excluded = recommender.recommend(user, new RecipeRequest("계란은 빼줘"));

        assertThat(excluded.reason()).isEqualTo(RecipeRecommendReason.NO_RECIPE_MATCH);
        assertThat(excluded.source()).isNull();
        assertThat(excluded.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("필수 계란과 제외 달걀이 같은 그룹이면 다른 보유 재료가 있어도 추천을 보류한다")
    void conflictingAliases() {
        basket(productInIndex("마늘 1망", "마늘", "채소·버섯"));
        conditions(Intent.RECOMMEND, List.of("달걀"), List.of(), List.of("계란"));

        var result = recommender.recommend(user, new RecipeRequest("계란은 꼭 넣고 달걀은 빼줘"));

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.NO_CONDITION_MATCH);
        assertThat(result.source()).isNull();
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("어묵을 필수로 지정하고 양파를 추가로 제외하면 양파를 미사용으로 표시한다")
    void requiredFishCakeAndOptionalOnion() {
        var potato = productInIndex("감자 1개", "감자", "채소·버섯");
        var onion = productInIndex("양파 1개", "양파", "채소·버섯");
        basket(potato, onion);
        publish("a", "감자를 찐다.", "", evidence("감자", "감자 1개"));
        var both = publish("b", "재료를 끓인다.", "", evidence("감자", "감자 1개"),
            evidence("양파", "양파 1개"), evidence("어묵", "어묵 1장"));
        var soup = publish("c", "재료를 끓인다.", "", evidence("감자", "감자 1개"), evidence("어묵", "어묵 1장"));
        conditions(Intent.RECOMMEND, List.of(), List.of(), List.of("어묵"));
        choose(both);
        var first = recommender.recommend(user, new RecipeRequest("어묵을 꼭 넣어줘"));
        assertThat(first.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(first.source().recipeId()).isEqualTo("b");
        assertThat(first.cartUsed()).containsExactlyInAnyOrder("감자", "양파");

        conditions(Intent.RECOMMEND, List.of("양파"), List.of(), List.of("어묵"));
        choose(soup);
        var next = recommender.recommend(user, new RecipeRequest("어묵을 꼭 넣고 양파는 빼줘"));
        assertThat(next.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(next.source().recipeId()).isEqualTo("c");
        assertThat(next.cartUsed()).containsExactly("감자");
        assertThat(next.cartUnused()).containsExactly("양파");
        assertThat(next.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("집에 있는 계란을 필수로 지정하면 달걀 원문을 선택하고 집 보유로 표시한다")
    void requiredEggAtHomeMatchesAlternateSpelling() {
        var garlic = productInIndex("마늘 1망", "마늘", "채소·버섯");
        productInIndex("계란 10구", "계란", "달걀·알류");
        basket(garlic);
        var soup = publish("soup", "마늘과 달걀을 끓인다.", "달걀",
            evidence("마늘", "마늘 1쪽"), evidence("달걀", "달걀 1개"));
        conditions(Intent.RECOMMEND, List.of(), List.of("계란"), List.of("계란"));
        choose(soup);

        var result = recommender.recommend(user, new RecipeRequest("계란은 집에 있어. 계란을 꼭 넣어줘"));

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.source().recipeId()).isEqualTo("soup");
        assertThat(result.ingredientMatches()).filteredOn(match -> match.sourceText().equals("달걀 1개"))
            .singleElement().satisfies(match -> assertThat(match.state()).isEqualTo("AT_HOME"));
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("원문에 연결할 근거가 없는 두 계란 SKU 중 하나를 임의로 배정하거나 구매로 돌리지 않는다")
    void ambiguousCartIdsRemainUnassigned() {
        var garlic = productInIndex("마늘 1망", "마늘", "채소·버섯");
        var eggA = productInIndex("계란 10구", "계란", "달걀·알류");
        var eggB = productInIndex("계란 6구", "계란", "달걀·알류");
        basket(garlic, eggA, eggB);
        var soup = publish("soup", "마늘과 달걀을 끓인다.", "달걀",
            evidence("마늘", "마늘 1쪽"), evidence("달걀", "달걀 1개"));
        choose(soup);

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.ingredientMatches()).filteredOn(match -> match.sourceText().equals("달걀 1개"))
            .singleElement().satisfies(match -> {
                assertThat(match.cartId()).isEmpty();
                assertThat(match.state()).isEqualTo("UNCERTAIN");
            });
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("용도 표기가 없는 넙치도 광어 원문의 보유 재료로 연결한다")
    void fishWithoutUseLabelAnchorsRecipe() {
        var fish = productInIndex("넙치/기타", "넙치", "생선");
        basket(fish);
        var carpaccio = publish("carpaccio", "광어회를 얇게 썬다.", "광어", evidence("광어", "횟감용 광어 100g"));
        choose(carpaccio);

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.ingredientMatches()).singleElement().satisfies(m -> {
            assertThat(m.state()).isEqualTo("IN_CART");
            assertThat(m.cartId()).isEqualTo(fish.getProductId().toString());
        });
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("횟감용 넙치 상품이면 광어 원문의 보유 상품으로 반환한다")
    void verifiedRawFishCanAnchorRecipe() {
        var fish = productInIndex("횟감용 넙치 필렛", "넙치", "생선");
        basket(fish);
        var carpaccio = publish("carpaccio", "광어회를 얇게 썬다.", "광어", evidence("광어", "횟감용 광어 100g"));
        choose(carpaccio);

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.ingredientMatches()).singleElement().satisfies(match -> {
            assertThat(match.state()).isEqualTo("IN_CART");
            assertThat(match.cartId()).isEqualTo(fish.getProductId().toString());
        });
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("횟감에 쓸 수 있는 상품이 구매 검색의 세 번째면 앞의 두 상품을 건너뛰고 반환한다")
    void thirdRankedFishSurvivesFormFiltering() {
        var garlic = productInIndex("마늘 1망", "마늘", "채소·버섯");
        var eligible = productInIndex("횟감용 넙치 필렛", "넙치", "생선", Instant.EPOCH);
        productInIndex("넙치 구이용", "넙치", "생선", Instant.EPOCH.plusSeconds(1));
        productInIndex("넙치 매운탕용", "넙치", "생선", Instant.EPOCH.plusSeconds(2));
        basket(garlic);
        var carpaccio = publish("carpaccio", "광어를 얇게 썬다.", "광어",
            evidence("마늘", "마늘 1쪽"), evidence("광어", "횟감용 광어 100g"));
        choose(carpaccio);

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.missingRecommendations()).singleElement().satisfies(card ->
            assertThat(card.products()).extracting(ProductSummaryResponse::productId)
                .containsExactly(eligible.getProductId()));
    }

    @Test
    @DisplayName("조리 단계에 횟감용이 등장해도 넙치 보유를 인정한다")
    void stepUsingAlternateNameAcceptsCartFish() {
        var fish = productInIndex("넙치/기타", "넙치", "생선");
        basket(fish);
        var carpaccio = publish("carpaccio", "넙치는 횟감용을 사용해 얇게 썬다.", "넙치", evidence("광어", "광어 100g"));
        choose(carpaccio);

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.ingredientMatches()).singleElement().satisfies(m -> {
            assertThat(m.state()).isEqualTo("IN_CART");
            assertThat(m.cartId()).isEqualTo(fish.getProductId().toString());
        });
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"넙치 필렛 (횟감용이 아닙니다)", "손질 넙치(가열용)"})
    @DisplayName("횟감 용도를 부정하거나 가열용인 상품은 횟감용 광어로 인정하지 않는다")
    void negatedProductFormCannotAnchorRecipe(String title) {
        var fish = productInIndex(title, "넙치", "생선");
        basket(fish);
        var carpaccio = publish("carpaccio", "광어를 얇게 썬다.", "광어", evidence("광어", "횟감용 광어 100g"));
        choose(carpaccio);

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.NO_CONDITION_MATCH);
        assertThat(result.source()).isNull();
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("같은 그룹의 두 SKU 중 하나만 횟감용이면 그 상품의 ID를 보유 근거로 반환한다")
    void onlySuitableFishSkuIsIdentified() {
        var cookingFish = productInIndex("넙치 매운탕용", "넙치", "생선");
        var eligible = productInIndex("횟감용 넙치 필렛", "넙치", "생선");
        basket(cookingFish, eligible);
        var carpaccio = publish("carpaccio", "광어를 얇게 썬다.", "광어", evidence("광어", "횟감용 광어 100g"));
        choose(carpaccio);

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.ingredientMatches()).singleElement().satisfies(match -> {
            assertThat(match.state()).isEqualTo("IN_CART");
            assertThat(match.cartId()).isEqualTo(eligible.getProductId().toString());
        });
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"deferred", "changed", "new"})
    @DisplayName("계란과 달걀이 게시되면 보류·변경·신규 판매명의 계란도 달걀 보유로 인정한다")
    void publishedEggAliasAppliesToCartProduct(String status) {
        var egg = productInIndex("계란 10구", "계란", "달걀·알류");
        setProductVote(egg, status);
        var garlic = productInIndex("마늘", "마늘", "채소·버섯");
        basket(egg, garlic);
        var soup = publish("soup", "끓인다.", "", evidence("달걀", "달걀 1개"), evidence("마늘", "마늘 1쪽"));
        choose(soup);
        var result = recommender.recommend(user, request);
        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.ingredientMatches()).filteredOn(m -> m.sourceText().equals("달걀 1개"))
            .singleElement().satisfies(match -> {
                assertThat(match.state()).isEqualTo("IN_CART");
                assertThat(match.cartId()).isEqualTo(egg.getProductId().toString());
            });
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"deferred", "changed", "new"})
    @DisplayName("달걀이 부족하면 보류·변경·신규 판매명의 계란도 구매 상품으로 반환한다")
    void publishedEggAliasAppliesToPurchasableProduct(String status) {
        var egg = productInIndex("계란 10구", "계란", "달걀·알류");
        setProductVote(egg, status);
        var garlic = productInIndex("마늘", "마늘", "채소·버섯");
        basket(garlic);
        var soup = publish("soup", "끓인다.", "", evidence("달걀", "달걀 1개"), evidence("마늘", "마늘 1쪽"));
        choose(soup);

        var result = recommender.recommend(user, request);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.missingRecommendations()).singleElement().satisfies(card -> {
            assertThat(card.ingredientName()).isEqualTo("달걀 1개");
            assertThat(card.products()).extracting(ProductSummaryResponse::productId)
                .containsExactly(egg.getProductId());
        });
    }

    private void setProductVote(ProductDocument egg, String status) {
        var id = egg.getProductId().toString();
        approved.remove(id);
        if ("deferred".equals(status)) {
            deferred.add(id);
        } else if ("changed".equals(status)) {
            approved.put(id, new IngredientAliases.ProductProof("계란", "다른 판매명", "달걀·알류", "계란", "INGREDIENT"));
        }
    }

    private ProductDocument productInIndex(String name, String key, String category) {
        return productInIndex(name, key, category, Instant.EPOCH);
    }

    private ProductDocument productInIndex(String name, String key, String category, Instant updatedAt) {
        var product = new ProductDocument(UUID.randomUUID(), name, null, category, category, 1000L,
            "ON_SALE", updatedAt, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(product, "normalizedIngredientName", key);
        var normalization = new ProductDocument.IngredientNormalization("ko-v2", key, key, "INGREDIENT");
        org.springframework.test.util.ReflectionTestUtils.setField(product, "ingredientNormalization", normalization);
        approved.put(product.getProductId().toString(), new IngredientAliases.ProductProof(key, name, category,
            key, "INGREDIENT"));
        return operations.save(product);
    }

    private RecipeRequest request;

    private void basket(ProductDocument... products) {
        operations.indexOps(ProductDocument.class).refresh();
        var items = Arrays.stream(products)
            .map(p -> new CartItemInfo(UUID.randomUUID(), p.getProductId(), p.getProductName())).toList();
        request = new RecipeRequest("요리 추천해 줘");
        conditions(Intent.RECOMMEND, List.of(), List.of(), List.of());
        when(cart.getCart(user)).thenReturn(ResponseDto.ok(new CartInfo(items)));
    }

    private RecipeDocument.Evidence evidence(String key, String quote) {
        return new RecipeDocument.Evidence(key, quote, "INGREDIENT");
    }

    private RecipeDocument publish(String id, String step, String stepKey, RecipeDocument.Evidence... entries) {
        var evidence = List.of(entries);
        var source = new RecipeDocument(id, id, evidence.stream().map(RecipeDocument.Evidence::quote)
            .collect(java.util.stream.Collectors.joining(", ")), List.of(step), "https://example.org/" + id,
            "시험 원문", "test", "hash", 1, null, null, "ko-v2",
            evidence.stream().map(RecipeDocument.Evidence::key).toList(),
            stepKey.isEmpty() ? List.of() : List.of(stepKey),
            evidence, stepKey.isEmpty() ? List.of() : List.of(new RecipeDocument.StepEvidence(1, stepKey, stepKey)));
        operations.save(source);
        operations.indexOps(RecipeDocument.class).refresh();
        return source;
    }

    private void choose(RecipeDocument source) {
        var choice = new SourceSelection(Status.MATCH, source.recipeId(), List.of(1),
            source.steps().getFirst());
        org.mockito.Mockito.doReturn(Optional.of(choice)).when(gateway)
            .callInteractive(org.mockito.ArgumentMatchers.anyString(),
                eq(SourceSelection.class), eq("test"));
    }

    private void conditions(Intent intent, List<String> excluded, List<String> home, List<String> required) {
        var interpretation = new RecipeInterpretation(intent, List.of(), excluded, home, required, List.of());
        org.mockito.Mockito.doReturn(Optional.of(interpretation)).when(gateway)
            .call(eq(LlmCallKind.INTERACTIVE), org.mockito.ArgumentMatchers.anyString(),
                eq(RecipeInterpretation.class));
    }
}
