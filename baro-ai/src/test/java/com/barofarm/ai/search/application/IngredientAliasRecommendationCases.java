package com.barofarm.ai.search.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.barofarm.ai.common.ingredient.IngredientAliases;
import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.recommend.application.RecipeRecommendService;
import com.barofarm.ai.recommend.application.RecommendationMetrics;
import com.barofarm.ai.recommend.application.dto.RecipeRecommendReason;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Choice;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Ingredient;
import com.barofarm.ai.recommend.application.port.RecipeSelection.IngredientState;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Intent;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Interpretation;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Status;
import com.barofarm.ai.recommend.domain.RecipeSource;
import com.barofarm.ai.recommend.infrastructure.client.CartClient;
import com.barofarm.ai.recommend.infrastructure.client.dto.CartInfo;
import com.barofarm.ai.recommend.infrastructure.client.dto.CartItemInfo;
import com.barofarm.ai.recommend.infrastructure.elasticsearch.RecipeSourceSearch;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding;
import com.barofarm.ai.search.application.dto.product.ProductSummaryResponse;
import com.barofarm.ai.search.domain.ProductDocument;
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
        recommender = new RecipeRecommendService(cart, new ProductSearchService(operations),
            new RecipeGrounding(gateway, "test"), new RecipeSourceSearch(operations),
            new RecommendationMetrics(new SimpleMeterRegistry()), this::snapshot);
    }

    @ParameterizedTest
    @CsvSource({"광어,우럭", "감자,감자과자", "옥수수,옥수수전분", "달걀,메추리알"})
    @DisplayName("다른 어종과 가공품은 후보나 구매 카드로 연결되지 않는다")
    void rejectsDifferentIngredient(String cartKey, String recipeKey) {
        basket(productInIndex(cartKey, cartKey, "식품"));
        publish("different", "준비한다.", "", evidence(recipeKey, recipeKey + " 1개"));

        var result = recommender.recommendFromCartWithMissing(user);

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
        choose(soup, owned("달걀 1개", egg));

        var result = recommender.recommendFromCartWithMissing(user);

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
        choose(twoGroups, owned("마늘 1쪽", garlic), owned("감자 1개", potato));

        var result = recommender.recommendFromCartWithMissing(user);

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
        choose(soup, owned("마늘 1쪽", garlic),
            new Ingredient("달걀 1개", "", IngredientState.NOT_FOUND_IN_CART, "달걀"));

        var result = recommender.recommendFromCartWithMissing(user);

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
    void currentRecipeChecksExcludedGroupInTableAndSteps(boolean eggInTable) {
        var garlic = productInIndex("마늘 1망", "마늘", "채소·버섯");
        basket(garlic);
        var source = eggInTable
            ? publish("soup", "마늘을 끓인다.", "마늘", evidence("마늘", "마늘 1쪽"), evidence("달걀", "달걀 1개"))
            : publish("soup", "달걀을 풀어 넣는다.", "달걀", evidence("마늘", "마늘 1쪽"));
        choose(source, owned("마늘 1쪽", garlic));
        conditions(Intent.CURRENT_RECIPE, List.of(), List.of(), List.of());
        assertThat(recommender.recommend(user, List.of("이 요리는 어떻게 만들어?"), "soup").reason())
            .isEqualTo(RecipeRecommendReason.OK);
        conditions(Intent.CURRENT_RECIPE, List.of("계란"), List.of(), List.of());

        var excluded = recommender.recommend(user, List.of("이 요리에서 계란은 빼줘"), "soup");

        assertThat(excluded.reason()).isIn(RecipeRecommendReason.NO_RECIPE_MATCH,
            RecipeRecommendReason.NO_CONDITION_MATCH);
        assertThat(excluded.source()).isNull();
        assertThat(excluded.missingRecommendations()).isEmpty();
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
        choose(soup, owned("마늘 1쪽", garlic), new Ingredient("달걀 1개", "", IngredientState.AT_HOME, ""));

        var result = recommender.recommend(user, List.of("계란은 집에 있어. 계란을 꼭 넣어줘"), null);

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
        choose(soup, owned("마늘 1쪽", garlic));

        var result = recommender.recommendFromCartWithMissing(user);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.ingredientMatches()).filteredOn(match -> match.sourceText().equals("달걀 1개"))
            .singleElement().satisfies(match -> {
                assertThat(match.cartId()).isEmpty();
                assertThat(match.state()).isEqualTo("UNCERTAIN");
            });
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("용도 표기가 없는 넙치도 광어 원문의 보유 재료로 연결한다")
    void fishWithoutUseLabelAnchorsRecipe(boolean reportsOwned) {
        var fish = productInIndex("넙치/기타", "넙치", "생선");
        basket(fish);
        var carpaccio = publish("carpaccio", "광어회를 얇게 썬다.", "광어", evidence("광어", "횟감용 광어 100g"));
        if (reportsOwned) {
            choose(carpaccio, owned("횟감용 광어 100g", fish));
        } else {
            choose(carpaccio);
        }

        var result = recommender.recommendFromCartWithMissing(user);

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
        choose(carpaccio, owned("횟감용 광어 100g", fish));

        var result = recommender.recommendFromCartWithMissing(user);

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
        choose(carpaccio, owned("마늘 1쪽", garlic),
            new Ingredient("횟감용 광어 100g", "", IngredientState.NOT_FOUND_IN_CART, "광어"));

        var result = recommender.recommendFromCartWithMissing(user);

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
        choose(carpaccio, owned("광어 100g", fish));

        var result = recommender.recommendFromCartWithMissing(user);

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
        choose(carpaccio, owned("횟감용 광어 100g", fish));

        var result = recommender.recommendFromCartWithMissing(user);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.NO_CONDITION_MATCH);
        assertThat(result.source()).isNull();
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("같은 그룹의 두 SKU 중 하나만 횟감용이면 그 상품의 ID를 보유 근거로 반환한다")
    void onlySuitableFishSkuIsIdentified(boolean modelNamesEligibleSku) {
        var cookingFish = productInIndex("넙치 매운탕용", "넙치", "생선");
        var eligible = productInIndex("횟감용 넙치 필렛", "넙치", "생선");
        basket(cookingFish, eligible);
        var carpaccio = publish("carpaccio", "광어를 얇게 썬다.", "광어", evidence("광어", "횟감용 광어 100g"));
        if (modelNamesEligibleSku) {
            choose(carpaccio, owned("횟감용 광어 100g", eligible));
        } else {
            choose(carpaccio);
        }

        var result = recommender.recommendFromCartWithMissing(user);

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
        choose(soup, owned("달걀 1개", egg), owned("마늘 1쪽", garlic));
        var result = recommender.recommendFromCartWithMissing(user);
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
        choose(soup, owned("마늘 1쪽", garlic), new Ingredient("달걀 1개", "", IngredientState.NOT_FOUND_IN_CART, "달걀"));

        var result = recommender.recommendFromCartWithMissing(user);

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

    private void basket(ProductDocument... products) {
        operations.indexOps(ProductDocument.class).refresh();
        var items = Arrays.stream(products).map(p -> new CartItemInfo(p.getProductId(), p.getProductName())).toList();
        when(cart.getCart(user)).thenReturn(ResponseDto.ok(new CartInfo(items)));
    }

    private RecipeSource.Evidence evidence(String key, String quote) {
        return new RecipeSource.Evidence(key, quote, "INGREDIENT");
    }

    private RecipeSource publish(String id, String step, String stepKey, RecipeSource.Evidence... entries) {
        var evidence = List.of(entries);
        var source = new RecipeSource(id, id, evidence.stream().map(RecipeSource.Evidence::quote)
            .collect(java.util.stream.Collectors.joining(", ")), List.of(step), "https://example.org/" + id,
            "시험 원문", "test", "hash", 1, null, null, "ko-v2",
            evidence.stream().map(RecipeSource.Evidence::key).toList(),
            stepKey.isEmpty() ? List.of() : List.of(stepKey),
            evidence, stepKey.isEmpty() ? List.of() : List.of(new RecipeSource.StepEvidence(1, stepKey, stepKey)));
        operations.save(source);
        operations.indexOps(RecipeSource.class).refresh();
        return source;
    }

    private Ingredient owned(String quote, ProductDocument sku) {
        return new Ingredient(quote, sku.getProductId().toString(), IngredientState.IN_CART, "");
    }

    private void choose(RecipeSource source, Ingredient... ingredients) {
        var choice = new Choice(Status.MATCH, source.recipeId(), List.of(1), source.steps().getFirst(),
            List.of(ingredients));
        org.mockito.Mockito.doReturn(Optional.of(choice)).when(gateway)
            .callInteractive(org.mockito.ArgumentMatchers.anyString(), eq(Choice.class), eq("test"));
    }

    private void conditions(Intent intent, List<String> excluded, List<String> home, List<String> required) {
        var interpretation = new Interpretation(intent, List.of(), excluded, home, required, List.of());
        org.mockito.Mockito.doReturn(Optional.of(interpretation)).when(gateway)
            .call(eq(LlmCallKind.INTERACTIVE), org.mockito.ArgumentMatchers.anyString(),
                eq(Interpretation.class), any());
    }
}
