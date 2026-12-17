package com.barofarm.ai.recipe.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.client.CartClient;
import com.barofarm.ai.recipe.controller.RecipeController;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.CartInfo;
import com.barofarm.ai.recipe.dto.CartItemInfo;
import com.barofarm.ai.recipe.dto.IngredientRecommendResponse;
import com.barofarm.ai.recipe.dto.RecipeRecommendReason;
import com.barofarm.ai.recipe.dto.RecipeRequest;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.barofarm.ai.recipe.schema.EvidenceField;
import com.barofarm.ai.recipe.schema.RecipeChoice;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeChoice.Status;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Item;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.ItemState;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSummaryResponse;
import com.barofarm.ai.search.service.ProductSearchService;
import com.barofarm.dto.ResponseDto;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 장바구니·상품 색인·모델 응답을 고정해 어떤 원문과 구매 카드가 실제 API 응답까지 전달되는지 확인한다. */
class RecipeRecommendServiceTest {
    private static final UUID USER = UUID.randomUUID();
    private static final UUID POTATO = UUID.randomUUID();
    private static final RecipeRequest REQUEST = new RecipeRequest("요리 추천해 줘");
    private static final RecipeDocument SOURCE = new RecipeDocument("E:1", "감자국", "감자 1개, 새우젓 1큰술",
        List.of("감자를 썬다.", "새우젓을 넣고 끓인다."), "https://example.org", "제공처", "expert", "hash", 1, null, null, "ko-v2",
        List.of("감자", "새우젓"), List.of(),
        List.of(new RecipeDocument.Evidence("감자", "감자 1개", "INGREDIENT"),
            new RecipeDocument.Evidence("새우젓", "새우젓 1큰술", "INGREDIENT")), List.of());
    private final CartClient cart = mock(CartClient.class, org.mockito.Mockito.CALLS_REAL_METHODS);
    private final ProductSearchService products = mock(ProductSearchService.class);
    private final RecipeAiService grounding = mock(RecipeAiService.class);
    private final RecipeRepository sources = mock(RecipeRepository.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final RecipeRecommendService service = new RecipeRecommendService(cart, products, grounding, sources,
        new RecommendationMetrics(registry));
    private final List<CartProduct> actual = List.of(new CartProduct(POTATO.toString(), "감자 1kg", "감자·고구마", "감자"));
    private final Item potato = new Item(POTATO.toString(), ItemState.KNOWN, "감자", EvidenceField.INDEX, "감자");

    @ParameterizedTest
    @ValueSource(strings = {"감자 없이 요리해 줘", "감자는 빼고 추천해", "감자를 넣지 말아 주세요",
        "감자 안 쓰고 싶어", "감자 없이 못 먹어. 꼭 넣어 줘"})
    void searchUsesOnlyInterpretedConditions(String query) {
        fillCart();
        interpretation(Intent.RECOMMEND, List.of(query), List.of(potato), List.of());
        assertThat(service.recommend(USER, new RecipeRequest(query)).reason())
            .isEqualTo(RecipeRecommendReason.NO_RECIPE_MATCH);
        verify(sources).searchPublic(List.of("감자"), List.of(), List.of(), IngredientAliases.EMPTY, "");
    }

    /** 빈 장바구니와 유효한 상품이 없는 경우, 쇼핑 서비스 조회 실패를 각각 다른 사유로 반환한다. */
    @Test
    void invalidOrUnavailableCartSkipsModel() {
        var itemWithoutProductId = new CartItemInfo(POTATO, null, "감자");
        when(cart.getCart(USER))
            .thenReturn(ResponseDto.ok(null))
            .thenReturn(ResponseDto.ok(new CartInfo(List.of(itemWithoutProductId))))
            .thenThrow(new IllegalStateException("shopping down"));

        assertThat(service.recommend(USER, REQUEST).reason()).isEqualTo(RecipeRecommendReason.EMPTY_CART);
        assertThat(service.recommend(USER, REQUEST).reason()).isEqualTo(RecipeRecommendReason.NO_ELIGIBLE_ITEMS);
        assertThat(service.recommend(USER, REQUEST).reason()).isEqualTo(RecipeRecommendReason.UPSTREAM_ERROR);
        assertThat(registry.get("recommendation.results.reason").tag("reason", "upstream_error").counter().count())
            .isEqualTo(1.0);
        verifyNoInteractions(products, sources, grounding);
    }

    /** 사용자가 장바구니의 모든 재료를 제외하면 원문 검색과 선택을 건너뛴다. */
    @Test
    void allItemsExcludedSkipsSecondCall() {
        fillCart();
        var msgs = List.of("감자 빼줘. 집에 두부 있어");
        interpretation(Intent.RECOMMEND, msgs, List.of(potato), List.of("감자"));
        assertThat(service.recommend(USER, new RecipeRequest(msgs.getFirst())).reason()).isEqualTo(RecipeRecommendReason.NO_CONDITION_MATCH);
        verifyNoInteractions(sources);
        verify(grounding, never()).choose(anyList(), anyList(), any(), anyList(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    /** 장바구니의 유일한 재료가 제외되면 집에 있는 마늘만으로 추천을 시작하지 않는다. */
    @Test
    void homeGarlicCannotReplaceExcludedCartOnion() {
        UUID onion = UUID.randomUUID();
        var messages = List.of("양파는 빼고, 집에 마늘은 있어");
        var listed = List.of(new CartProduct(onion.toString(), "양파 1kg", "양파·마늘·파·생강", "양파"));
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(new CartItemInfo(onion, onion, "양파 1kg")))));
        when(products.findByIds(List.of(onion))).thenReturn(List.of(food(onion, "양파 1kg", "양파·마늘·파·생강", "양파")));
        var request = new RecipeInterpretation(Intent.RECOMMEND,
            List.of(new Item(onion.toString(), ItemState.KNOWN, "양파", EvidenceField.INDEX, "양파")),
            List.of("양파"), List.of("마늘"), List.of(), List.of());
        when(grounding.interpretSingle(listed, messages.getFirst())).thenReturn(Optional.of(request));

        var result = service.recommend(USER, new RecipeRequest(messages.getFirst()));

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.NO_CONDITION_MATCH);
        assertThat(result.missingRecommendations()).isEmpty();
        verifyNoInteractions(sources);
        verify(products, never()).searchPurchaseCandidates(anyList(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    @DisplayName("전체 조리법은 원문 순서로, 근거는 선택한 순서로, 요청 조건은 필수·제외·도구 순서로 표시한다")
    void keepsInstructionEvidenceAndConditionOrder() {
        fillCart();
        String query = "감자는 꼭 넣고 양파는 빼 줘. 오븐은 쓰지 마";
        var intent = new RecipeInterpretation(Intent.RECOMMEND, List.of(potato),
            List.of("양파"), List.of(), List.of("감자"), List.of("오븐"));
        when(grounding.interpretSingle(actual, query)).thenReturn(Optional.of(intent));
        when(sources.searchPublic(List.of("감자"), List.of("양파"), List.of("감자"), IngredientAliases.EMPTY, ""))
            .thenReturn(List.of(SOURCE));
        var selection = new RecipeChoice(Status.MATCH, SOURCE.recipeId(), List.of(2, 1),
            "감자를 쓸 수 있어요.", choice().ingredients());
        when(grounding.choose(actual, List.of(query), intent, List.of(SOURCE), true))
            .thenReturn(Optional.of(selection));

        var result = service.recommend(USER, new RecipeRequest(query));

        assertThat(result.instructions()).isEqualTo("1. 감자를 썬다.\n2. 새우젓을 넣고 끓인다.");
        assertThat(result.evidenceSteps()).extracting(step -> step.number()).containsExactly(2, 1);
        assertThat(result.evidenceSteps()).extracting(step -> step.text())
            .containsExactly("새우젓을 넣고 끓인다.", "감자를 썬다.");
        assertThat(result.verifiedConditions()).containsExactly("감자 필수", "양파 제외", "오븐 미사용");
        assertThat(result.answer()).isEqualTo(selection.answer());
    }

    @Test
    @DisplayName("집에 있는 새우젓은 재료표에 표시하되 장바구니 보유 목록과 구매 카드에서는 뺀다")
    void homeIngredientAppearsOnlyInIngredientMatches() {
        fillCart();
        String query = "집에 새우젓이 있어";
        var intent = new RecipeInterpretation(Intent.RECOMMEND, List.of(potato), List.of(),
            List.of("새우젓"), List.of(), List.of());
        when(grounding.interpretSingle(actual, query)).thenReturn(Optional.of(intent));
        when(sources.searchPublic(List.of("감자"), List.of(), List.of(), IngredientAliases.EMPTY, ""))
            .thenReturn(List.of(SOURCE));
        var selection = new RecipeChoice(Status.MATCH, SOURCE.recipeId(), List.of(2), "감자국을 추천해요.", List.of(
            new Ingredient("감자 1개", POTATO.toString(), IngredientState.IN_CART, ""),
            new Ingredient("새우젓 1큰술", "", IngredientState.AT_HOME, "")));
        when(grounding.choose(actual, List.of(query), intent, List.of(SOURCE), true))
            .thenReturn(Optional.of(selection));

        var result = service.recommend(USER, new RecipeRequest(query));

        assertThat(result.ownedIngredients()).containsExactly("감자");
        assertThat(result.cartUsed()).containsExactly("감자");
        assertThat(result.ingredientMatches()).extracting(match -> match.state()).containsExactly("IN_CART", "AT_HOME");
        assertThat(result.verifiedConditions()).isEmpty();
        assertThat(result.missingRecommendations()).isEmpty();
        verify(products, never()).searchPurchaseCandidates(anyList(), org.mockito.ArgumentMatchers.anyInt());
    }

    /** 색인된 상품 재료명과 원문으로 추천하고, 원문의 조리 순서와 근거 번호를 유지한다. */
    @Test
    void firstRecommendationUsesIndexedIngredientAndKeepsOriginalSteps() throws Exception {
        selectPotatoSoup();
        var result = service.recommend(USER, REQUEST);
        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.source().recipeId()).isEqualTo(SOURCE.recipeId());
        assertThat(result.ingredients()).isEqualTo(SOURCE.ingredientsText());
        assertThat(result.evidenceSteps().get(0).text()).isEqualTo(SOURCE.steps().get(1));
        assertThat(result.instructions()).contains("1. 감자를 썬다.", "2. 새우젓을 넣고 끓인다.");
        assertThat(result.ownedIngredients()).containsExactly("감자");
        assertThat(result.missingCoreIngredients()).isEmpty();
        assertThat(result.ingredientMatches()).hasSize(2);
        assertThat(result.missingRecommendations()).isEmpty();
        verify(products).searchPurchaseCandidates(List.of("새우젓"), 2);

        var sku = food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓");
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenReturn(List.of(List.of(sku)));
        var controller = new RecipeController(service);
        var mvc = MockMvcBuilders.standaloneSetup(controller).addPlaceholderValue("api.v1", "/api/v1").build();
        String card = "$.data.missingRecommendations[0]";
        mvc.perform(post("/api/v1/recommendations/recipes/{id}", USER).header("X-User-Id", USER)
            .contentType("application/json").content("{\"query\":\"요리 추천해 줘\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath(card + ".products[0].productId").value(sku.getProductId().toString()))
            .andExpect(jsonPath(card + ".conditionalProducts").doesNotHaveJsonPath());
    }

    /** 구매 후보 검색이 실패해도 이미 선택한 원문 레시피는 돌려준다. */
    @Test
    void productMatchIsLinkedAndProductSearchFailurePreservesRecipe() {
        selectPotatoSoup();
        var sku = food(UUID.randomUUID(), "젓갈/새우젓", "젓갈", "새우젓");
        var secondSku = food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓");
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenReturn(List.of(List.of(sku, secondSku)))
            .thenThrow(new IllegalStateException("product ES down"));
        var first = service.recommend(USER, REQUEST);
        assertThat(first.missingRecommendations().get(0).products())
            .containsExactly(ProductSummaryResponse.from(sku), ProductSummaryResponse.from(secondSku));
        var retry = service.recommend(USER, REQUEST);
        assertThat(retry.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(retry.ingredientMatches()).isEqualTo(first.ingredientMatches());
        assertThat(registry.get("recommendation.results.reason").tag("reason", "ok").counter().count()).isEqualTo(2.0);
        assertThat(retry.source().recipeId()).isEqualTo(SOURCE.recipeId());
        assertThat(retry.missingRecommendations()).isEmpty();
    }

    /** 검색 결과가 없을 때, 모델 응답이 잘못됐을 때, 조건에 맞는 요리가 없을 때의 응답 사유를 구분한다. */
    @Test
    void noCandidateSkipsSecondCallAndBadModelAnswersAreDistinctFromNoMatch() {
        fillCart();
        var intent = interpretation(Intent.RECOMMEND, List.of(REQUEST.query()), List.of(potato), List.of());
        when(sources.searchPublic(List.of("감자"), List.of(), List.of(), IngredientAliases.EMPTY, ""))
            .thenReturn(List.of())
            .thenReturn(List.of(SOURCE));
        assertThat(service.recommend(USER, REQUEST).reason()).isEqualTo(RecipeRecommendReason.NO_RECIPE_MATCH);
        verify(grounding, never()).choose(anyList(), anyList(), any(), anyList(), org.mockito.ArgumentMatchers.anyBoolean());
        when(grounding.choose(actual, List.of(REQUEST.query()), intent, List.of(SOURCE), true))
            .thenReturn(Optional.empty())
            .thenReturn(Optional.of(new RecipeChoice(Status.NO_MATCH, "", List.of(), "", List.of())));
        var failed = service.recommend(USER, REQUEST);
        assertThat(failed.reason()).isEqualTo(RecipeRecommendReason.GENERATION_FAILED);
        assertThat(failed.source()).isNull();
        assertThat(failed.missingRecommendations()).isEmpty();
        assertThat(registry.get("recommendation.results.reason").tag("reason", "generation_failed").counter().count())
            .isEqualTo(1.0);
        assertThat(service.recommend(USER, REQUEST).reason()).isEqualTo(RecipeRecommendReason.NO_CONDITION_MATCH);
        verify(products, never()).searchPurchaseCandidates(anyList(), org.mockito.ArgumentMatchers.anyInt());
    }
    @Test
    @DisplayName("현재 판매 상품을 조회할 수 없으면 저장된 장바구니 이름으로 추천하지 않는다")
    void cartNameAloneCannotRestoreAnUnavailableProduct() {
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(new CartItemInfo(POTATO, POTATO, "제주 햇감자 1kg")))));
        when(products.findByIds(List.of(POTATO))).thenReturn(List.of());

        var result = service.recommend(USER, REQUEST);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.NO_IDENTIFIED_INGREDIENT);
        verifyNoInteractions(grounding);
    }

    @Test
    @DisplayName("새우젓 검색에 김치와 새우살만 있으면 부족 재료 원문과 레시피를 남기고 카드를 비운다")
    void unconfirmedSearchHitsDoNotBecomePurchaseCards() {
        selectPotatoSoup();
        var kimchi = food(UUID.randomUUID(), "새우젓으로 맛낸 김치", "조림·밑반찬", "김치");
        var shrimp = food(UUID.randomUUID(), "손질 새우살", "새우·게", "새우");
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenReturn(List.of(List.of(kimchi, shrimp)));

        var result = service.recommend(USER, REQUEST);

        assertThat(result.source().recipeId()).isEqualTo(SOURCE.recipeId());
        assertThat(result.ingredients()).contains("새우젓 1큰술");
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("장바구니 상품 하나를 조회할 수 없으면 감자 요리는 추천하고 새우젓 보유 여부는 미확인으로 남긴다")
    void unresolvedCartProductMakesOtherwiseMissingIngredientUncertain() {
        UUID unresolved = UUID.randomUUID();
        var items = List.of(new CartItemInfo(POTATO, POTATO, "감자 1kg"), new CartItemInfo(unresolved, unresolved, "새우젓 300g"));
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(items)));
        when(products.findByIds(List.of(POTATO, unresolved))).thenReturn(List.of(food(POTATO, "감자 1kg", "감자·고구마", "감자")));
        var intent = interpretation(Intent.RECOMMEND, List.of(REQUEST.query()), List.of(potato), List.of());
        when(sources.searchPublic(List.of("감자"), List.of(), List.of(), IngredientAliases.EMPTY, "")).thenReturn(List.of(SOURCE));
        when(grounding.choose(actual, List.of(REQUEST.query()), intent, List.of(SOURCE), false)).thenReturn(Optional.of(choice()));

        var result = service.recommend(USER, REQUEST);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.source().recipeId()).isEqualTo(SOURCE.recipeId());
        assertThat(result.ingredientMatches()).filteredOn(match -> match.sourceText().equals("새우젓 1큰술"))
            .singleElement().satisfies(match -> {
                assertThat(match.state()).isEqualTo("UNCERTAIN");
                assertThat(match.searchTerm()).isEmpty();
            });
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @Test
    void unavailableCartItemBlocksRepeatPurchase() {
        var shrimp = UUID.randomUUID();
        var soldOut = food(shrimp, "새우젓", "젓갈", "새우젓");
        org.springframework.test.util.ReflectionTestUtils.setField(soldOut, "status", "SOLD_OUT");
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(
            new CartItemInfo(POTATO, POTATO, "감자"), new CartItemInfo(shrimp, shrimp, "새우젓")))));
        when(products.findByIds(List.of(POTATO, shrimp))).thenReturn(List.of(
            food(POTATO, "감자 1kg", "감자·고구마", "감자"), soldOut));
        var intent = interpretation(Intent.RECOMMEND, List.of(REQUEST.query()), List.of(potato), List.of());
        when(sources.searchPublic(List.of("감자"), List.of(), List.of(), IngredientAliases.EMPTY, ""))
            .thenReturn(List.of(SOURCE));
        when(grounding.choose(actual, List.of(REQUEST.query()), intent, List.of(SOURCE), false)).thenReturn(Optional.of(choice()));

        var result = service.recommend(USER, REQUEST);
        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.ingredientMatches().getLast().state()).isEqualTo("UNCERTAIN");
        verify(products, never()).searchPurchaseCandidates(anyList(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void unidentifiedButRetrievedCartItemDoesNotSuppressOtherPurchaseCards() {
        UUID mixed = UUID.randomUUID();
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(
            new CartItemInfo(POTATO, POTATO, "감자 1kg"), new CartItemInfo(mixed, mixed, "혼합 꾸러미")))));
        when(products.findByIds(List.of(POTATO, mixed))).thenReturn(List.of(
            food(POTATO, "감자 1kg", "감자·고구마", "감자"), food(mixed, "혼합 꾸러미", "채소", null)));
        var listed = List.of(actual.getFirst(), new CartProduct(mixed.toString(), "혼합 꾸러미", "채소", null));
        var intent = new RecipeInterpretation(Intent.RECOMMEND, listed.stream().map(CartProduct::indexedItem).toList(),
            List.of(), List.of(), List.of(), List.of());
        when(grounding.interpretSingle(listed, REQUEST.query())).thenReturn(Optional.of(intent));
        when(sources.searchPublic(List.of("감자"), List.of(), List.of(), IngredientAliases.EMPTY, "")).thenReturn(List.of(SOURCE));
        when(grounding.choose(listed, List.of(REQUEST.query()), intent, List.of(SOURCE), false)).thenReturn(Optional.of(choice()));
        var sku = food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓");
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenReturn(List.of(List.of(sku)));

        assertThat(service.recommend(USER, REQUEST).missingRecommendations()).singleElement()
            .satisfies(card -> assertThat(card.products()).extracting(ProductSummaryResponse::productId)
                .containsExactly(sku.getProductId()));
    }

    @Test
    void purchasableSnackWithoutIngredientReturnsUnidentifiedWithoutModelCall() {
        var snack = food(POTATO, "감자깡", "과자", null);
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(new CartItemInfo(POTATO, POTATO, "감자깡")))));
        when(products.findByIds(List.of(POTATO))).thenReturn(List.of(snack));
        var gateway = mock(LlmGateway.class);
        var liveGrounding = new RecipeAiService(gateway, "test");
        var recommender = new RecipeRecommendService(cart, products, liveGrounding, sources,
            new RecommendationMetrics(new SimpleMeterRegistry()));

        assertThat(recommender.recommend(USER, REQUEST).reason())
            .isEqualTo(RecipeRecommendReason.NO_IDENTIFIED_INGREDIENT);
        verifyNoInteractions(gateway, sources);
    }

    /** 부족한 재료마다 원문에 적힌 분량과 구매 가능한 상품을 함께 전달한다. */
    @Test
    void requestShowsGarlicInOneProductList() throws Exception {
        fillCart();
        var messages = List.of("마늘을 넣고 싶어");
        var intent = interpretation(Intent.RECOMMEND, messages, List.of(potato), List.of());
        var source = new RecipeDocument("E:2", "마늘감자볶음", "감자 1개, 다진 마늘 1큰술",
            List.of("감자와 다진 마늘을 볶는다."), "https://example.org/garlic", "제공처", "expert", "hash", 1, null, null, "ko-v2",
            List.of("감자", "마늘"), List.of(),
            List.of(new RecipeDocument.Evidence("감자", "감자 1개", "INGREDIENT"),
                new RecipeDocument.Evidence("마늘", "다진 마늘 1큰술", "INGREDIENT")), List.of());
        when(sources.searchPublic(List.of("감자"), List.of(), List.of(), IngredientAliases.EMPTY, "")).thenReturn(List.of(source));
        when(grounding.choose(actual, messages, intent, List.of(source), true)).thenReturn(Optional.of(new RecipeChoice(
            Status.MATCH, source.recipeId(), List.of(1), "마늘을 넣은 감자볶음이에요.", List.of(
                new Ingredient("감자 1개", POTATO.toString(), IngredientState.IN_CART, ""),
                new Ingredient("다진 마늘 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "마늘")))));
        var sku = food(UUID.randomUUID(), "깐마늘", "양파·마늘·파·생강", "마늘");
        when(products.searchPurchaseCandidates(List.of("마늘"), 2)).thenReturn(List.of(List.of(sku)));
        var mvc = MockMvcBuilders.standaloneSetup(new RecipeController(service))
            .addPlaceholderValue("api.v1", "/api/v1").build();
        String card = "$.data.missingRecommendations[0]";
        mvc.perform(post("/api/v1/recommendations/recipes/{id}", USER).header("X-User-Id", USER)
                .contentType("application/json").content("{\"query\":\"마늘을 넣고 싶어\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath(card + ".ingredientName").value("다진 마늘 1큰술"))
            .andExpect(jsonPath(card + ".products[0].productId").value(sku.getProductId().toString()))
            .andExpect(jsonPath(card + ".conditionalProducts").doesNotHaveJsonPath());
    }

    @Test
    @DisplayName("키가 없거나 모호하거나 검색어가 빈 재료만 남으면 상품 검색과 구매 판정을 생략한다")
    void noSearchableIngredientsSkipPurchases() {
        var messages = List.of("감자 요리를 알려줘");
        selectForRequest(messages, List.of());

        var result = service.recommend(USER, new RecipeRequest(messages.getFirst()));

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.missingRecommendations()).isEmpty();
        verify(products).findByIds(List.of(POTATO));
        verifyNoMoreInteractions(products);
    }

    @Test
    @DisplayName("마늘 검색 결과가 비어도 다음 새우젓 상품은 새우젓 카드에만 담는다")
    void emptyFirstResultKeepsSecondIngredientLabel() {
        var garlic = new Ingredient("다진 마늘 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "마늘");
        var shrimp = new Ingredient("새우젓 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "새우젓");
        selectForRequest(List.of(REQUEST.query()), List.of(garlic, shrimp));
        var product = food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓");
        when(products.searchPurchaseCandidates(List.of("마늘", "새우젓"), 2))
            .thenReturn(List.of(List.of(), List.of(product)));

        var result = service.recommend(USER, REQUEST);

        assertThat(result.missingRecommendations()).containsExactly(
            new IngredientRecommendResponse("새우젓 1큰술", List.of(ProductSummaryResponse.from(product))));
        verify(products).findByIds(List.of(POTATO));
        verify(products).searchPurchaseCandidates(List.of("마늘", "새우젓"), 2);
        verifyNoMoreInteractions(products);
    }

    @Test
    @DisplayName("새우젓만 다시 검색하면 마늘은 그대로 두고 새우젓에는 새 검색 결과만 표시한다")
    void supplementReplacesOnlyTheAffectedGroup() {
        var garlic = new Ingredient("다진 마늘 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "마늘");
        var shrimp = new Ingredient("새우젓 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "새우젓");
        selectForRequest(List.of(REQUEST.query()), List.of(garlic, shrimp));
        var garlicProduct = food(UUID.randomUUID(), "깐마늘", "채소", "마늘");
        var original = food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓");
        var unrelated = food(UUID.randomUUID(), "새우젓으로 맛낸 김치", "밑반찬", "김치");
        var replacement = food(UUID.randomUUID(), "국산 새우젓", "젓갈", "새우젓");
        when(products.searchPurchaseCandidates(List.of("마늘", "새우젓"), 2))
            .thenReturn(List.of(List.of(garlicProduct), List.of(original, unrelated)));
        when(products.searchSuitableCandidates(eq(List.of("새우젓")), eq(2), any())).thenReturn(List.of(replacement));

        var result = service.recommend(USER, REQUEST);

        assertThat(result.missingRecommendations()).containsExactly(
            new IngredientRecommendResponse("다진 마늘 1큰술", List.of(ProductSummaryResponse.from(garlicProduct))),
            new IngredientRecommendResponse("새우젓 1큰술", List.of(ProductSummaryResponse.from(replacement))));
        verify(products).findByIds(List.of(POTATO));
        verify(products).searchPurchaseCandidates(List.of("마늘", "새우젓"), 2);
        verify(products).searchSuitableCandidates(eq(List.of("새우젓")), eq(2), any());
        verifyNoMoreInteractions(products);
    }

    @Test
    void sameProductIsShownOnlyOnceAcrossIngredientCards() {
        var shrimp = new Ingredient("새우젓 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "새우젓");
        selectForRequest(List.of(REQUEST.query()), List.of(shrimp, shrimp));
        var sku = food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓");
        when(products.searchPurchaseCandidates(List.of("새우젓", "새우젓"), 2))
            .thenReturn(List.of(List.of(sku), List.of(sku)));
        assertThat(service.recommend(USER, REQUEST).missingRecommendations())
            .flatExtracting(IngredientRecommendResponse::products).containsExactly(ProductSummaryResponse.from(sku));
    }

    @ParameterizedTest(name = "최초 후보 {0}개 중 적격 {1}개를 보충 검색 없이 표시한다")
    @CsvSource({"0, 0", "1, 0", "1, 1", "2, 2"})
    void incompleteOrSuitablePageSkipsSupplement(int initial, int expected) {
        selectPotatoSoup();
        var valid = List.of(food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓"),
            food(UUID.randomUUID(), "국산 새우젓", "젓갈", "새우젓"));
        var candidates = initial > expected
            ? List.of(food(UUID.randomUUID(), "새우젓으로 맛낸 김치", "조림·밑반찬", "김치")) : valid.subList(0, initial);
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenReturn(List.of(candidates));

        var result = service.recommend(USER, REQUEST);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.missingRecommendations()).flatExtracting(IngredientRecommendResponse::products)
            .containsExactlyElementsOf(valid.stream().limit(expected).map(ProductSummaryResponse::from).toList());
        verify(products).findByIds(List.of(POTATO));
        verify(products).searchPurchaseCandidates(List.of("새우젓"), 2);
        verifyNoMoreInteractions(products);
    }

    @Test
    @DisplayName("보충 검색이 실패하면 첫 검색 상품도 표시하지 않고 레시피는 유지한다")
    void failedSupplementKeepsRecipeWithoutPartialCards() {
        selectPotatoSoup();
        var shrimp = food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓");
        var kimchi = food(UUID.randomUUID(), "새우젓으로 맛낸 김치", "조림·밑반찬", "김치");
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenReturn(List.of(List.of(shrimp, kimchi)));
        when(products.searchSuitableCandidates(eq(List.of("새우젓")), eq(2), any()))
            .thenThrow(new IllegalStateException("supplement unavailable"));

        var response = service.recommend(USER, REQUEST);

        assertThat(response.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(response.source().recipeId()).isEqualTo(SOURCE.recipeId());
        assertThat(response.missingRecommendations()).isEmpty();
        verify(products).searchSuitableCandidates(eq(List.of("새우젓")), eq(2), any());
    }

    @Test
    @DisplayName("최초 두 상품 중 하나가 다른 재료이면 한 번 보충해 세 번째 적격 상품까지 검색 순서대로 표시한다")
    void supplementSkipsUnrelatedProductAndKeepsSearchOrder() {
        selectPotatoSoup();
        var first = food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓");
        var unrelated = food(UUID.randomUUID(), "새우젓으로 맛낸 김치", "조림·밑반찬", "김치");
        var third = food(UUID.randomUUID(), "국산 새우젓", "젓갈", "새우젓");
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenReturn(List.of(List.of(first, unrelated)));
        when(products.searchSuitableCandidates(eq(List.of("새우젓")), eq(2), any())).thenAnswer(call -> {
            Predicate<ProductDocument> suitable = call.getArgument(2);
            return List.of(first, unrelated, third).stream().filter(suitable).limit(2).toList();
        });

        var result = service.recommend(USER, REQUEST);

        assertThat(result.missingRecommendations()).containsExactly(new IngredientRecommendResponse("새우젓 1큰술",
            List.of(ProductSummaryResponse.from(first), ProductSummaryResponse.from(third))));
        var calls = inOrder(products);
        calls.verify(products).findByIds(List.of(POTATO));
        calls.verify(products).searchPurchaseCandidates(List.of("새우젓"), 2);
        calls.verify(products).searchSuitableCandidates(eq(List.of("새우젓")), eq(2), any());
        verifyNoMoreInteractions(products);
    }

    @ParameterizedTest(name = "해석 결과가 {0}일 때 구매 검색 없이 {1}을 한 번 기록한다")
    @CsvSource({", GENERATION_FAILED", "OUT_OF_SCOPE, NO_CONDITION_MATCH"})
    void failedRequestSkipsPurchases(Intent intent, RecipeRecommendReason reason) {
        fillCart();
        var messages = List.of("부족한 재료를 알려줘");
        if (intent == null) {
            when(grounding.interpretSingle(actual, messages.getFirst())).thenReturn(Optional.empty());
        } else {
            interpretation(intent, messages, List.of(potato), List.of());
        }

        var result = service.recommend(USER, new RecipeRequest(messages.getFirst()));

        assertThat(result.reason()).isEqualTo(reason);
        assertThat(result.source()).isNull();
        assertThat(result.missingRecommendations()).isEmpty();
        verifyNoInteractions(sources);
        verify(products).findByIds(List.of(POTATO));
        verifyNoMoreInteractions(products);
        assertOnlyReason(reason);
    }

    private void assertOnlyReason(RecipeRecommendReason reason) {
        assertThat(registry.find("recommendation.results.reason").counters()).singleElement().satisfies(counter -> {
            assertThat(counter.getId().getTag("reason")).isEqualTo(reason.name().toLowerCase(Locale.ROOT));
            assertThat(counter.count()).isEqualTo(1.0);
        });
    }

    @Test
    @DisplayName("전체 장바구니에서 사용한 그룹과 미사용 그룹과 미식별 항목을 구분한다")
    void cartShowsUnusedAndUnknownItems() {
        var beef = UUID.randomUUID();
        var unknown = UUID.randomUUID();
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(
            new CartItemInfo(POTATO, POTATO, "감자"), new CartItemInfo(beef, beef, "소고기"),
            new CartItemInfo(unknown, unknown, "꾸러미")))));
        when(products.findByIds(List.of(POTATO, beef, unknown))).thenReturn(List.of(
            food(POTATO, "감자 1kg", "감자·고구마", "감자"), food(beef, "소고기", "소고기", "소고기")));
        var listed = List.of(actual.getFirst(), new CartProduct(beef.toString(), "소고기", "소고기", "소고기"));
        var intent = new RecipeInterpretation(Intent.RECOMMEND, listed.stream().map(CartProduct::indexedItem).toList(),
            List.of(), List.of(), List.of(), List.of());
        when(grounding.interpretSingle(listed, REQUEST.query())).thenReturn(Optional.of(intent));
        when(sources.searchPublic(List.of("감자", "소고기"), List.of(), List.of(), IngredientAliases.EMPTY, ""))
            .thenReturn(List.of(SOURCE));
        when(grounding.choose(listed, List.of(REQUEST.query()), intent, List.of(SOURCE), false)).thenReturn(Optional.of(choice()));
        var response = service.recommend(USER, REQUEST);
        assertThat(response.cartUsed()).containsExactly("감자");
        assertThat(response.cartUnused()).containsExactly("소고기");
        assertThat(response.unknownItemIds()).containsExactly(unknown);
    }

    private void selectPotatoSoup() {
        fillCart();
        var intent = interpretation(Intent.RECOMMEND, List.of(REQUEST.query()), List.of(potato), List.of());
        when(sources.searchPublic(List.of("감자"), List.of(), List.of(), IngredientAliases.EMPTY, "")).thenReturn(List.of(SOURCE));
        when(grounding.choose(actual, List.of(REQUEST.query()), intent, List.of(SOURCE), true)).thenReturn(Optional.of(choice()));
    }

    private RecipeDocument selectForRequest(List<String> messages, List<Ingredient> searchable) {
        fillCart();
        var intent = interpretation(Intent.RECOMMEND, messages, List.of(potato), List.of());
        var source = new RecipeDocument("E:3", "감자국", "감자 1개, 소금 약간, 대파와 양파, 두부 한 모, 새우젓 1큰술, 다진 마늘 1큰술",
            List.of("감자와 양념을 끓인다."), "https://example.org/soup", "제공처", "expert", "hash", 1, null, null, "ko-v2",
            List.of("감자", "대파", "양파", "두부", "새우젓", "마늘"), List.of(),
            List.of(new RecipeDocument.Evidence("감자", "감자 1개", "INGREDIENT"),
                new RecipeDocument.Evidence("대파", "대파와 양파", "INGREDIENT"),
                new RecipeDocument.Evidence("양파", "대파와 양파", "INGREDIENT"),
                new RecipeDocument.Evidence("두부", "두부 한 모", "INGREDIENT"),
                new RecipeDocument.Evidence("새우젓", "새우젓 1큰술", "INGREDIENT"),
                new RecipeDocument.Evidence("마늘", "다진 마늘 1큰술", "INGREDIENT")), List.of());
        var ingredients = new ArrayList<>(List.of(
            new Ingredient("감자 1개", POTATO.toString(), IngredientState.IN_CART, ""),
            new Ingredient("소금 약간", "", IngredientState.NOT_FOUND_IN_CART, "소금"),
            new Ingredient("대파와 양파", "", IngredientState.NOT_FOUND_IN_CART, "대파"),
            new Ingredient("두부 한 모", "", IngredientState.NOT_FOUND_IN_CART, " ")));
        ingredients.addAll(searchable);
        when(sources.searchPublic(List.of("감자"), List.of(), List.of(), IngredientAliases.EMPTY, "")).thenReturn(List.of(source));
        when(grounding.choose(actual, messages, intent, List.of(source), true)).thenReturn(Optional.of(new RecipeChoice(
            Status.MATCH, source.recipeId(), List.of(1), "감자국을 추천해요.", ingredients)));
        return source;
    }

    private void fillCart() {
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(new CartItemInfo(POTATO, POTATO, "감자 1kg")))));
        when(products.findByIds(List.of(POTATO))).thenReturn(List.of(food(POTATO, "감자 1kg", "감자·고구마", "감자")));
    }

    private static ProductDocument food(UUID id, String name, String category, String ingredient) {
        var product = new ProductDocument(id, name, UUID.randomUUID(), "SHOP_X", category, 1000L, "ON_SALE",
            Instant.EPOCH, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(product, "normalizedIngredientName", ingredient);
        return product;
    }

    private RecipeInterpretation interpretation(Intent intent, List<String> messages, List<Item> items, List<String> excluded) {
        var result = new RecipeInterpretation(intent, items, excluded, List.of(), List.of(), List.of());
        when(grounding.interpretSingle(actual, messages.getFirst())).thenReturn(Optional.of(result));
        return result;
    }

    private RecipeChoice choice() {
        return new RecipeChoice(Status.MATCH, SOURCE.recipeId(), List.of(2), "감자를 쓸 수 있어요.", List.of(
            new Ingredient("감자 1개", POTATO.toString(), IngredientState.IN_CART, ""),
            new Ingredient("새우젓 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "새우젓")));
    }
}
