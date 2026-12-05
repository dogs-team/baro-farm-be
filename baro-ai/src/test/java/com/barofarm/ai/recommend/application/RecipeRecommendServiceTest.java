package com.barofarm.ai.recommend.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.barofarm.ai.common.exception.GlobalExceptionHandler;
import com.barofarm.ai.recommend.application.dto.RecipeRecommendReason;
import com.barofarm.ai.recommend.application.port.RecipeSelection.CartProduct;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Choice;
import com.barofarm.ai.recommend.application.port.RecipeSelection.EvidenceField;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Ingredient;
import com.barofarm.ai.recommend.application.port.RecipeSelection.IngredientState;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Intent;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Interpretation;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Item;
import com.barofarm.ai.recommend.application.port.RecipeSelection.ItemState;
import com.barofarm.ai.recommend.application.port.RecipeSelection.PurchaseMatch;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Status;
import com.barofarm.ai.recommend.domain.RecipeSource;
import com.barofarm.ai.recommend.infrastructure.client.CartClient;
import com.barofarm.ai.recommend.infrastructure.client.dto.CartInfo;
import com.barofarm.ai.recommend.infrastructure.client.dto.CartItemInfo;
import com.barofarm.ai.recommend.infrastructure.elasticsearch.RecipeSourceSearch;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding;
import com.barofarm.ai.recommend.presentation.RecommendationController;
import com.barofarm.ai.search.application.ProductSearchService;
import com.barofarm.ai.search.application.dto.product.ProductSummaryResponse;
import com.barofarm.ai.search.domain.ProductDocument;
import com.barofarm.dto.ResponseDto;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 장바구니·상품 색인·모델 응답을 고정해 어떤 원문과 구매 카드가 실제 API 응답까지 전달되는지 확인한다. */
class RecipeRecommendServiceTest {
    private static final UUID USER = UUID.randomUUID();
    private static final UUID POTATO = UUID.randomUUID();
    private static final RecipeSource SOURCE = new RecipeSource("E:1", "감자국", "감자 1개, 새우젓 1큰술",
        List.of("감자를 썬다.", "새우젓을 넣고 끓인다."), "https://example.org", "제공처", "expert", "hash", 1, null, null, "ko-v2",
        List.of("감자", "새우젓"), List.of(),
        List.of(new RecipeSource.Evidence("감자", "감자 1개", "INGREDIENT"),
            new RecipeSource.Evidence("새우젓", "새우젓 1큰술", "INGREDIENT")), List.of());
    private final CartClient cart = mock(CartClient.class, org.mockito.Mockito.CALLS_REAL_METHODS);
    private final ProductSearchService products = mock(ProductSearchService.class);
    private final RecipeGrounding grounding = mock(RecipeGrounding.class);
    private final RecipeSourceSearch sources = mock(RecipeSourceSearch.class);
    private final RecipeRecommendService service = new RecipeRecommendService(cart, products, grounding, sources,
        new RecommendationMetrics(new SimpleMeterRegistry()));
    private final List<CartProduct> actual = List.of(new CartProduct(POTATO.toString(), "감자 1kg", "감자·고구마", "감자"));
    private final Item potato = new Item(POTATO.toString(), ItemState.KNOWN, "감자", EvidenceField.INDEX, "감자");

    /** 빈 장바구니와 유효한 상품이 없는 경우, 쇼핑 서비스 조회 실패를 각각 다른 사유로 반환한다. */
    @Test
    void invalidOrUnavailableCartSkipsModel() {
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(null), ResponseDto.ok(new CartInfo(List.of(
            new CartItemInfo(null, "감자"))))).thenThrow(new IllegalStateException("shopping down"));
        assertThat(service.recommendFromCartWithMissing(USER).reason()).isEqualTo(RecipeRecommendReason.EMPTY_CART);
        assertThat(service.recommendFromCartWithMissing(USER).reason()).isEqualTo(RecipeRecommendReason.NO_ELIGIBLE_ITEMS);
        assertThat(service.recommendFromCartWithMissing(USER).reason()).isEqualTo(RecipeRecommendReason.UPSTREAM_ERROR);
        verifyNoInteractions(products, sources, grounding);
    }

    /** 식별 실패와 사용자의 재료 제외를 구분하며 두 경우 모두 원문 선택 호출을 생략한다. */
    @Test
    void noIdentifiedItemAndAllItemsExcludedSkipSecondCall() {
        fillCart();
        var msgs = List.of("감자 빼줘", "집에 두부 있어");
        interpretation(Intent.RECOMMEND, msgs, List.of(new Item(POTATO.toString(), ItemState.UNKNOWN, "", EvidenceField.NONE, "")), List.of());
        assertThat(service.recommend(USER, msgs, null).reason()).isEqualTo(RecipeRecommendReason.NO_IDENTIFIED_INGREDIENT);
        interpretation(Intent.RECOMMEND, msgs, List.of(potato), List.of("감자"));
        assertThat(service.recommend(USER, msgs, null).reason()).isEqualTo(RecipeRecommendReason.NO_CONDITION_MATCH);
        verifyNoInteractions(sources);
        verify(grounding, never()).choose(anyList(), anyList(), any(), anyList(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    /** 장바구니의 유일한 재료가 제외되면 집에 있는 마늘만으로 추천을 시작하지 않는다. */
    @Test
    void homeGarlicCannotReplaceExcludedCartOnion() {
        UUID onion = UUID.randomUUID();
        var messages = List.of("양파는 빼고, 집에 마늘은 있어");
        var listed = List.of(new CartProduct(onion.toString(), "양파 1kg", "양파·마늘·파·생강", "양파"));
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(new CartItemInfo(onion, "양파 1kg")))));
        when(products.findByIds(List.of(onion))).thenReturn(List.of(food(onion, "양파 1kg", "양파·마늘·파·생강", "양파")));
        var request = new Interpretation(Intent.RECOMMEND,
            List.of(new Item(onion.toString(), ItemState.KNOWN, "양파", EvidenceField.INDEX, "양파")),
            List.of("양파"), List.of("마늘"), List.of(), List.of());
        when(grounding.interpret(listed, messages)).thenReturn(Optional.of(request));

        var result = service.recommend(USER, messages, null);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.NO_CONDITION_MATCH);
        assertThat(result.missingRecommendations()).isEmpty();
        verifyNoInteractions(sources);
        verify(products, never()).searchPurchaseCandidates(anyList(), org.mockito.ArgumentMatchers.anyInt());
    }

    /** 색인된 상품 재료명과 원문으로 추천하고, 원문의 조리 순서와 근거 번호를 유지한다. */
    @Test
    void firstRecommendationUsesIndexedIngredientAndKeepsOriginalSteps() throws Exception {
        fillCart();
        var intent = interpretation(Intent.RECOMMEND, List.of(), List.of(potato), List.of());
        when(sources.search(List.of("감자"), List.of(), List.of(), null)).thenReturn(List.of(SOURCE));
        when(grounding.choose(actual, List.of(), intent, List.of(SOURCE), true)).thenReturn(Optional.of(choice()));
        var result = service.recommendFromCartWithMissing(USER);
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
        var controller = new RecommendationController(mock(PersonalizedRecommendService.class),
            service, mock(SimilarProductRecommendService.class));
        var mvc = MockMvcBuilders.standaloneSetup(controller).addPlaceholderValue("api.v1", "/api/v1").build();
        String card = "$.data.missingRecommendations[0]";
        mvc.perform(get("/api/v1/recommendations/recipes/{id}", USER).header("X-User-Id", USER))
            .andExpect(status().isOk())
            .andExpect(jsonPath(card + ".products[0].productId").value(sku.getProductId().toString()))
            .andExpect(jsonPath(card + ".conditionalProducts").doesNotHaveJsonPath());
    }

    /** 구매 후보 검색이 실패해도 이미 선택한 원문 레시피는 돌려준다. */
    @Test
    void productMatchIsLinkedAndProductSearchFailurePreservesRecipe() {
        fillCart();
        var intent = interpretation(Intent.CURRENT_RECIPE, List.of("이 요리에는 뭐가 들어가?"), List.of(potato), List.of());
        when(sources.findById(SOURCE.recipeId())).thenReturn(Optional.of(SOURCE));
        when(grounding.choose(anyList(), anyList(), eq(intent), eq(List.of(SOURCE)), eq(true))).thenReturn(Optional.of(choice()));
        var sku = food(UUID.randomUUID(), "젓갈/새우젓", "젓갈", "새우젓");
        var secondSku = food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓");
        when(grounding.confirmPurchases(anyList(), eq(List.of("이 요리에는 뭐가 들어가?")), eq(SOURCE.steps())))
            .thenReturn(Map.of("m1", List.of(
                new PurchaseMatch(secondSku.getProductId().toString(), EvidenceField.NAME, "새우젓"),
                new PurchaseMatch(sku.getProductId().toString(), EvidenceField.NAME, "새우젓"))));
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenReturn(List.of(List.of(sku, secondSku)))
            .thenThrow(new IllegalStateException("product ES down"));
        var first = service.recommend(USER, List.of("이 요리에는 뭐가 들어가?"), SOURCE.recipeId());
        assertThat(first.missingRecommendations().get(0).products())
            .containsExactly(ProductSummaryResponse.from(sku), ProductSummaryResponse.from(secondSku));
        var retry = service.recommend(USER, List.of("이 요리에는 뭐가 들어가?"), SOURCE.recipeId());
        assertThat(retry.source().recipeId()).isEqualTo(SOURCE.recipeId());
        assertThat(retry.missingRecommendations()).isEmpty();
        verify(sources, never()).search(anyList(), anyList(), anyList(), any());
    }

    /** 원문 후보가 없는 경우와 모델 검증 실패, 유효한 조건 불일치를 구분한다. */
    @Test
    void noCandidateSkipsSecondCallAndBadModelAnswersAreDistinctFromNoMatch() {
        fillCart();
        var intent = interpretation(Intent.RECOMMEND, List.of(), List.of(potato), List.of());
        when(sources.search(List.of("감자"), List.of(), List.of(), null)).thenReturn(List.of(), List.of(SOURCE));
        assertThat(service.recommendFromCartWithMissing(USER).reason()).isEqualTo(RecipeRecommendReason.NO_RECIPE_MATCH);
        verify(grounding, never()).choose(anyList(), anyList(), any(), anyList(), org.mockito.ArgumentMatchers.anyBoolean());
        when(grounding.choose(actual, List.of(), intent, List.of(SOURCE), true)).thenReturn(Optional.empty(),
            Optional.of(new Choice(Status.NO_MATCH, "", List.of(), "", List.of())));
        assertThat(service.recommendFromCartWithMissing(USER).reason()).isEqualTo(RecipeRecommendReason.GENERATION_FAILED);
        assertThat(service.recommendFromCartWithMissing(USER).reason()).isEqualTo(RecipeRecommendReason.NO_CONDITION_MATCH);
    }

    /** 후속 질문은 게이트웨이가 전달한 사용자 ID로 장바구니 소유자를 확인한다. */
    @Test
    void chatRequiresGatewayIdentity() throws Exception {
        var controller = new RecommendationController(mock(PersonalizedRecommendService.class),
            service, mock(SimilarProductRecommendService.class));
        var mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler())
            .addPlaceholderValue("api.v1", "/api/v1").build();
        String route = "/api/v1/recommendations/recipes/{id}/chat";
        String body = "{\"messages\":[\"양파를 빼줘\"]}";
        mvc.perform(post(route, USER).contentType("application/json").content(body)).andExpect(status().isBadRequest());
        mvc.perform(post(route, USER).header("X-User-Id", UUID.randomUUID()).contentType("application/json").content(body))
            .andExpect(status().isForbidden());
        mvc.perform(post(route, USER).header("X-User-Id", USER).contentType("application/json").content("{\"messages\":[]}"))
            .andExpect(status().isBadRequest());
        verifyNoInteractions(cart);
    }

    /** 다른 요리로 바꿔 달라는 요청은 검색 단계부터 직전 원문을 제외한다. */
    @Test
    void explicitRequestForAnotherDishExcludesTheDisplayedRecipeBeforeSelection() {
        fillCart();
        var previous = new RecipeSource("E:0", "감자볶음", "감자 1개", List.of("감자를 볶는다."),
            "https://example.org/previous", "제공처", "expert", "hash", 0, null, null, "ko-v2",
            List.of("감자"), List.of(),
            List.of(new RecipeSource.Evidence("감자", "감자 1개", "INGREDIENT")), List.of());
        for (String request : List.of("양파 빼고 다른 요리 추천해 줘", "다른 레시피도 보여줘", "다른 메뉴는?")) {
            var messages = List.of("프라이팬 없이", request);
            // 모델이 직전 원문 질문으로 분류해도 명시적으로 다른 요리를 요청하면 새 후보를 찾는다.
            Intent classification = request.endsWith("?") ? Intent.RECOMMEND : Intent.CURRENT_RECIPE;
            var intent = interpretation(classification, messages, List.of(potato), List.of("양파"));
            when(sources.findById("E:0")).thenReturn(Optional.of(previous));
            when(grounding.choose(actual, messages, intent, List.of(previous), true)).thenReturn(Optional.of(
                new Choice(Status.MATCH, "E:0", List.of(1), "직전 요리", choice().ingredients())));
            when(sources.search(List.of("감자"), List.of("양파"), List.of(), "E:0")).thenReturn(List.of(SOURCE));
            when(grounding.choose(actual, messages, intent, List.of(SOURCE), true)).thenReturn(Optional.of(choice()));

            assertThat(service.recommend(USER, messages, "E:0").source()).isNotNull()
                .extracting(s -> s.recipeId()).isEqualTo("E:1");
        }
    }

    /** 다른 재료에 관한 질문은 화면에 표시한 원문을 다시 조회한다. */
    @Test
    void followingQuestionAboutOtherIngredientsUsesTheCurrentDish() {
        fillCart();
        var messages = List.of("다른 레시피 보여줘", "이 요리에는 다른 재료도 들어가?");
        var intent = interpretation(Intent.CURRENT_RECIPE, messages, List.of(potato), List.of());
        when(sources.findById(SOURCE.recipeId())).thenReturn(Optional.of(SOURCE));
        when(grounding.choose(actual, messages, intent, List.of(SOURCE), true)).thenReturn(Optional.of(choice()));
        assertThat(service.recommend(USER, messages, SOURCE.recipeId()).source().recipeId())
            .isEqualTo(SOURCE.recipeId());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("현재 판매 상품을 조회할 수 없으면 저장된 장바구니 이름으로 추천하지 않는다")
    void cartNameAloneCannotRestoreAnUnavailableProduct() {
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(new CartItemInfo(POTATO, "제주 햇감자 1kg")))));
        when(products.findByIds(List.of(POTATO))).thenReturn(List.of());

        var result = service.recommendFromCartWithMissing(USER);

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.NO_ELIGIBLE_ITEMS);
        verifyNoInteractions(grounding);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("새우젓 검색에 김치와 새우살만 있으면 부족 재료 원문과 레시피를 남기고 카드를 비운다")
    void unconfirmedSearchHitsDoNotBecomePurchaseCards() {
        fillCart();
        var intent = interpretation(Intent.RECOMMEND, List.of(), List.of(potato), List.of());
        when(sources.search(List.of("감자"), List.of(), List.of(), null)).thenReturn(List.of(SOURCE));
        when(grounding.choose(actual, List.of(), intent, List.of(SOURCE), true)).thenReturn(Optional.of(choice()));
        var kimchi = food(UUID.randomUUID(), "새우젓으로 맛낸 김치", "조림·밑반찬", "김치");
        var shrimp = food(UUID.randomUUID(), "손질 새우살", "새우·게", "새우");
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenReturn(List.of(List.of(kimchi, shrimp)));

        var result = service.recommendFromCartWithMissing(USER);

        assertThat(result.source().recipeId()).isEqualTo(SOURCE.recipeId());
        verify(grounding, never()).confirmPurchases(anyList(), anyList(), anyList());
        assertThat(result.ingredients()).contains("새우젓 1큰술");
        assertThat(result.missingRecommendations()).isEmpty();
    }

    @Test
    @org.junit.jupiter.api.DisplayName("장바구니 상품 하나를 조회할 수 없으면 감자 요리는 추천하고 새우젓 보유 여부는 미확인으로 남긴다")
    void unresolvedCartProductMakesOtherwiseMissingIngredientUncertain() {
        UUID unresolved = UUID.randomUUID();
        var items = List.of(new CartItemInfo(POTATO, "감자 1kg"), new CartItemInfo(unresolved, "새우젓 300g"));
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(items)));
        when(products.findByIds(List.of(POTATO, unresolved))).thenReturn(List.of(food(POTATO, "감자 1kg", "감자·고구마", "감자")));
        var intent = interpretation(Intent.RECOMMEND, List.of(), List.of(potato), List.of());
        when(sources.search(List.of("감자"), List.of(), List.of(), null)).thenReturn(List.of(SOURCE));
        when(grounding.choose(actual, List.of(), intent, List.of(SOURCE), false)).thenReturn(Optional.of(choice()));

        var result = service.recommendFromCartWithMissing(USER);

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
    void unidentifiedButRetrievedCartItemDoesNotSuppressOtherPurchaseCards() {
        UUID mixed = UUID.randomUUID();
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(
            new CartItemInfo(POTATO, "감자 1kg"), new CartItemInfo(mixed, "혼합 꾸러미")))));
        when(products.findByIds(List.of(POTATO, mixed))).thenReturn(List.of(
            food(POTATO, "감자 1kg", "감자·고구마", "감자"), food(mixed, "혼합 꾸러미", "채소", null)));
        var listed = List.of(actual.getFirst(), new CartProduct(mixed.toString(), "혼합 꾸러미", "채소", null));
        var intent = new Interpretation(Intent.RECOMMEND, listed.stream().map(CartProduct::indexedItem).toList(),
            List.of(), List.of(), List.of(), List.of());
        when(grounding.interpret(listed, List.of())).thenReturn(Optional.of(intent));
        when(sources.search(List.of("감자"), List.of(), List.of(), null)).thenReturn(List.of(SOURCE));
        when(grounding.choose(listed, List.of(), intent, List.of(SOURCE), false)).thenReturn(Optional.of(choice()));
        var sku = food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓");
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenReturn(List.of(List.of(sku)));

        assertThat(service.recommendFromCartWithMissing(USER).missingRecommendations()).singleElement()
            .satisfies(card -> assertThat(card.products()).extracting(ProductSummaryResponse::productId)
                .containsExactly(sku.getProductId()));
    }

    @Test
    void purchasableSnackWithoutIngredientReturnsUnidentifiedWithoutModelCall() {
        var snack = food(POTATO, "감자깡", "과자", null);
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(new CartItemInfo(POTATO, "감자깡")))));
        when(products.findByIds(List.of(POTATO))).thenReturn(List.of(snack));
        var gateway = mock(com.barofarm.ai.common.llm.LlmGateway.class);
        var liveGrounding = new RecipeGrounding(gateway, "test");
        var recommender = new RecipeRecommendService(cart, products, liveGrounding, sources,
            new RecommendationMetrics(new SimpleMeterRegistry()));

        assertThat(recommender.recommendFromCartWithMissing(USER).reason())
            .isEqualTo(RecipeRecommendReason.NO_IDENTIFIED_INGREDIENT);
        verifyNoInteractions(gateway, sources);
    }

    /** 후속 질문의 구매 카드는 원문 재료와 검증한 상품을 단일 목록으로 전달한다. */
    @Test
    void chatShowsSelectedGarlicInOneProductList() throws Exception {
        fillCart();
        var messages = List.of("마늘을 넣고 싶어");
        var intent = interpretation(Intent.RECOMMEND, messages, List.of(potato), List.of());
        var source = new RecipeSource("E:2", "마늘감자볶음", "감자 1개, 다진 마늘 1큰술",
            List.of("감자와 다진 마늘을 볶는다."), "https://example.org/garlic", "제공처", "expert", "hash", 1, null, null, "ko-v2",
            List.of("감자", "마늘"), List.of(),
            List.of(new RecipeSource.Evidence("감자", "감자 1개", "INGREDIENT"),
                new RecipeSource.Evidence("마늘", "다진 마늘 1큰술", "INGREDIENT")), List.of());
        when(sources.search(List.of("감자"), List.of(), List.of(), null)).thenReturn(List.of(source));
        when(grounding.choose(actual, messages, intent, List.of(source), true)).thenReturn(Optional.of(new Choice(
            Status.MATCH, source.recipeId(), List.of(1), "마늘을 넣은 감자볶음이에요.", List.of(
                new Ingredient("감자 1개", POTATO.toString(), IngredientState.IN_CART, ""),
                new Ingredient("다진 마늘 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "다진 마늘")))));
        var sku = food(UUID.randomUUID(), "깐마늘", "양파·마늘·파·생강", "마늘");
        when(products.searchPurchaseCandidates(List.of("마늘"), 2)).thenReturn(List.of(List.of(sku)));
        when(grounding.confirmPurchases(anyList(), eq(messages), eq(source.steps()))).thenReturn(Map.of("m1", List.of(
            new PurchaseMatch(sku.getProductId().toString(), EvidenceField.NAME, "깐마늘"))));

        var controller = new RecommendationController(mock(PersonalizedRecommendService.class),
            service, mock(SimilarProductRecommendService.class));
        var mvc = MockMvcBuilders.standaloneSetup(controller).addPlaceholderValue("api.v1", "/api/v1").build();
        String card = "$.data.missingRecommendations[0]";
        mvc.perform(post("/api/v1/recommendations/recipes/{id}/chat", USER).header("X-User-Id", USER)
                .contentType("application/json").content("{\"messages\":[\"마늘을 넣고 싶어\"]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath(card + ".ingredientName").value("다진 마늘 1큰술"))
            .andExpect(jsonPath(card + ".products[0].productId").value(sku.getProductId().toString()))
            .andExpect(jsonPath(card + ".conditionalProducts").doesNotHaveJsonPath());
    }

    private void fillCart() {
        when(cart.getCart(USER)).thenReturn(ResponseDto.ok(new CartInfo(List.of(new CartItemInfo(POTATO, "감자 1kg")))));
        when(products.findByIds(List.of(POTATO))).thenReturn(List.of(food(POTATO, "감자 1kg", "감자·고구마", "감자")));
    }

    private static ProductDocument food(UUID id, String name, String category, String ingredient) {
        var product = new ProductDocument(id, name, UUID.randomUUID(), "SHOP_X", category, 1000L, "ON_SALE",
            Instant.EPOCH, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(product, "normalizedIngredientName", ingredient);
        return product;
    }

    private Interpretation interpretation(Intent intent, List<String> messages, List<Item> items, List<String> excluded) {
        var result = new Interpretation(intent, items, excluded, List.of(), List.of(), List.of());
        when(grounding.interpret(actual, messages)).thenReturn(Optional.of(result));
        return result;
    }

    private Choice choice() {
        return new Choice(Status.MATCH, SOURCE.recipeId(), List.of(2), "감자를 쓸 수 있어요.", List.of(
            new Ingredient("감자 1개", POTATO.toString(), IngredientState.IN_CART, ""),
            new Ingredient("새우젓 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "새우젓")));
    }
}
