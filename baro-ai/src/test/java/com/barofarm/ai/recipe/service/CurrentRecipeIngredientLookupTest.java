package com.barofarm.ai.recipe.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.client.CartClient;
import com.barofarm.ai.recipe.controller.RecipeController;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.CartInfo;
import com.barofarm.ai.recipe.dto.CartItemInfo;
import com.barofarm.ai.recipe.dto.IngredientRecommendResponse;
import com.barofarm.ai.recipe.dto.RecipeRecommendReason;
import com.barofarm.ai.recipe.dto.RecipeRecommendResponse;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.barofarm.ai.recipe.schema.EvidenceField;
import com.barofarm.ai.recipe.schema.RecipeChoice;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSummaryResponse;
import com.barofarm.ai.search.service.ProductSearchService;
import com.barofarm.dto.ResponseDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class CurrentRecipeIngredientLookupTest {
    private static final String ROUTE = "/api/v1/recommendations/recipes/{id}";
    private static final String SOUP_ID = "EXPERT:00de95b92a6550e18ff04ea5c3fd9873592cf043e6fbba60655d92846f5a0d41";
    private static final UUID GARLIC = UUID.fromString("0e918124-defb-5956-88b7-17fe771fef59");
    private static final UUID FRESH_EGGS = UUID.fromString("7f51f79f-e014-53d1-8e58-8e366903790e");
    private static final UUID TEN = UUID.fromString("c11fae03-a689-542d-81d8-63fccad08fe5");
    private static final UUID FIFTEEN = UUID.fromString("4490d020-ca88-5b82-80fc-83611c237eec");
    private static final String ALL = "부족한 재료를 알려줘";
    private static final String BUY = "부족한 달걀을 살 상품을 알려줘";
    private final UUID user = UUID.randomUUID();
    private final IngredientAliases dictionary = new IngredientAliases(1, List.of(List.of("달걀", "계란")));
    private final RecipeDocument soup = new RecipeDocument(SOUP_ID, "조랭이떡국", "마늘 1쪽, 달걀 1개, 조랭이떡 100g",
        List.of("마늘과 조랭이떡을 끓이고 달걀을 푼다."), "https://example.org/recipe", "제공처", "expert",
        "hash", 1, null, null, "ko-v2", List.of("마늘", "달걀", "조랭이떡"), List.of(),
        List.of(evidence("마늘", "마늘 1쪽"), evidence("달걀", "달걀 1개"), evidence("조랭이떡", "조랭이떡 100g")), List.of());
    private final CartClient cart = mock(CartClient.class, org.mockito.Mockito.CALLS_REAL_METHODS);
    private final ProductSearchService products = mock(ProductSearchService.class);
    private final RecipeRepository sources = mock(RecipeRepository.class);
    private final LlmGateway model = mock(LlmGateway.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> purchaseSearches = new ArrayList<>();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new RecipeController(new RecipeRecommendService(
        cart, products, new RecipeAiService(model, "test"), sources,
        new RecommendationMetrics(new SimpleMeterRegistry()), () -> dictionary)))
        .addPlaceholderValue("api.v1", "/api/v1").build();

    @BeforeEach
    void setUp() {
        fillCart(false);
        when(sources.findById(SOUP_ID)).thenReturn(Optional.of(soup));
        when(sources.search(eq(List.of("마늘")), eq(List.of()), eq(List.of()), isNull(), eq(dictionary)))
            .thenReturn(List.of(soup));
        var eggs = List.of(food(TEN, "똑똑한달걀 10구", "달걀"), food(FIFTEEN, "똑똑한달걀 15구", "달걀"));
        var riceCakes = List.of(food(UUID.randomUUID(), "조랭이떡 500g", "조랭이떡"));
        when(products.searchPurchaseCandidates(anyList(), anyInt(), eq(dictionary))).thenAnswer(call -> {
            List<String> terms = call.getArgument(0);
            purchaseSearches.addAll(terms);
            return terms.stream().map(term -> dictionary.matches(term, "달걀") ? eggs
                : term.equals("조랭이떡") ? riceCakes : List.<ProductDocument>of()).toList();
        });
    }

    @Test
    @DisplayName("마늘만 담고 첫 추천을 한 번 조회하면 떡국 원문, 부족한 달걀 1개와 달걀 두 상품이 함께 온다")
    void firstGetIncludesSourceEggStatusAndBothProducts() throws Exception {
        selectSoup();
        var first = request(get(ROUTE, user));
        assertThat(first.recipeName()).isEqualTo("조랭이떡국");
        assertEgg(first, "NOT_FOUND_IN_CART", "");
        assertEggCards(first);
    }

    @ParameterizedTest(name = "{0}에서 장바구니에 신선란을 추가하면 달걀 상태와 구매 카드가 함께 바뀐다")
    @ValueSource(strings = {ALL, BUY})
    void lookupRechecksCartAndUsesOnlyOneInterpretation(String question) throws Exception {
        boolean targeted = BUY.equals(question);
        interpret(targeted ? Intent.PURCHASE_INGREDIENT : Intent.MISSING_INGREDIENTS, targeted ? "달걀" : "", List.of());

        var missing = chat(SOUP_ID, question);
        assertEgg(missing, "NOT_FOUND_IN_CART", "");
        assertEggCards(missing);
        if (targeted) {
            assertThat(missing.missingRecommendations()).extracting(IngredientRecommendResponse::ingredientName)
                .containsExactly("달걀 1개");
        } else {
            assertThat(missing.missingRecommendations()).extracting(IngredientRecommendResponse::ingredientName)
                .containsExactlyInAnyOrder("달걀 1개", "조랭이떡 100g");
        }
        assertOnlyInterpretation();

        fillCart(true);
        purchaseSearches.clear();
        clearInvocations(model);
        var owned = chat(SOUP_ID, question);
        assertEgg(owned, "IN_CART", FRESH_EGGS.toString());
        assertThat(owned.missingRecommendations()).extracting(IngredientRecommendResponse::ingredientName)
            .doesNotContain("달걀 1개");
        assertThat(purchaseSearches).noneMatch(term -> dictionary.matches(term, "달걀"));
        assertOnlyInterpretation();
    }

    @Test
    @DisplayName("이전 발화에서 삶은 달걀만 요청했다면 후속 구매 질문에서도 형태 판정을 거쳐 일반 달걀을 제외한다")
    void previousPurchaseFormStillRequiresProductJudgment() throws Exception {
        String form = "달걀은 삶은 것만 사고 싶어";
        interpret(Intent.CURRENT_RECIPE, "", List.of());
        var choice = new RecipeChoice(RecipeChoice.Status.MATCH, SOUP_ID, List.of(1), "달걀 1개가 필요해요.", List.of(
            new Ingredient("마늘 1쪽", GARLIC.toString(), IngredientState.IN_CART, ""),
            new Ingredient("달걀 1개", "", IngredientState.NOT_FOUND_IN_CART, "삶은 달걀", "삶은 것만")));
        when(model.callInteractive(anyString(), eq(RecipeChoice.class), eq("test"))).thenReturn(Optional.of(choice));
        var raw = List.of(food(TEN, "똑똑한달걀 10구", "달걀"), food(FIFTEEN, "똑똑한달걀 15구", "달걀"));
        when(products.searchPurchaseCandidates(anyList(), anyInt(), eq(dictionary))).thenAnswer(call -> {
            List<String> terms = call.getArgument(0);
            return terms.stream().map(term -> term.contains("달걀") ? raw : List.<ProductDocument>of()).toList();
        });
        var rejected = raw.stream().map(p -> new RecipeAiService.PurchaseDecision(p.getProductId().toString(),
            false, EvidenceField.NONE, "")).toList();
        var answer = new RecipeAiService.PurchaseSelection(List.of(new RecipeAiService.PurchaseResult("m1", rejected)));
        when(model.call(eq(LlmCallKind.INTERACTIVE), anyString(), eq(RecipeAiService.PurchaseSelection.class)))
            .thenReturn(Optional.of(answer));

        var result = chat(SOUP_ID, form, BUY);
        assertEgg(result, "NOT_FOUND_IN_CART", "");
        assertThat(result.missingRecommendations()).isEmpty();
        verify(model).call(eq(LlmCallKind.INTERACTIVE), org.mockito.ArgumentMatchers.contains("삶은 것만"),
            eq(RecipeAiService.PurchaseSelection.class));
    }

    @Test
    @DisplayName("장바구니 한 상품을 확인할 수 없으면 달걀 보유 상태를 미확인으로 두고 구매 카드를 비운다")
    void unresolvedCartItemLeavesTargetUncertain() throws Exception {
        when(cart.getCart(user)).thenReturn(ResponseDto.ok(new CartInfo(List.of(
            new CartItemInfo(GARLIC, "깐마늘"), new CartItemInfo(FRESH_EGGS, "신선란")))));
        when(products.findByIds(List.of(GARLIC, FRESH_EGGS))).thenReturn(List.of(food(GARLIC, "깐마늘", "마늘")));
        interpret(Intent.PURCHASE_INGREDIENT, "달걀", List.of());

        var response = chat(SOUP_ID, BUY);
        assertEgg(response, "UNCERTAIN", "");
        assertThat(response.missingRecommendations()).isEmpty();
    }

    @Test
    @DisplayName("집에 달걀이 있다고 한 뒤 구매를 물으면 집 보유 상태를 안내하고 카드를 비운다")
    void previousHomeIngredientIsNotOfferedForPurchase() throws Exception {
        interpretationReply(new RecipeInterpretation(Intent.PURCHASE_INGREDIENT, List.of(), List.of(), List.of("달걀"),
            List.of(), List.of(), List.of(), "달걀"));

        var response = chat(SOUP_ID, "집에 달걀이 있어", BUY);
        assertEgg(response, "AT_HOME", "");
        assertThat(response.missingRecommendations()).isEmpty();
    }

    @ParameterizedTest(name = "{0}에서 모델이 발화 또는 원문과 맞지 않는 대상을 제시하면 상품을 연결하지 않는다")
    @ValueSource(strings = {"부족한 달걀을 살 상품을 알려줘", "두부를 살 상품을 알려줘"})
    void unsupportedPurchaseTargetDoesNotAuthorizeACard(String question) throws Exception {
        // 조랭이떡은 원문에만 있고, 두부는 해당 질문에만 있다.
        String target = BUY.equals(question) ? "조랭이떡" : "두부";
        interpret(Intent.PURCHASE_INGREDIENT, target, List.of());

        var response = chat(SOUP_ID, question);
        assertThat(response.missingRecommendations()).isEmpty();
        if ("두부".equals(target)) {
            assertThat(response.source()).isNotNull();
            assertThat(response.source().recipeId()).isEqualTo(SOUP_ID);
            assertThat(response.answer()).contains("두부");
        }
    }

    @Test
    @DisplayName("첫 추천 뒤 달걀을 빼 달라고 하면 떡국과 달걀 상품이 제외된다")
    void exclusionAfterFirstGetRemovesSoupAndEggCards() throws Exception {
        selectSoup();
        var first = request(get(ROUTE, user));
        assertEggCards(first);
        interpret(Intent.RECOMMEND, "", List.of("달걀"));

        var changed = chat(first.source().recipeId(), "달걀은 빼 줘");
        assertThat(changed.reason()).isIn(RecipeRecommendReason.NO_RECIPE_MATCH, RecipeRecommendReason.NO_CONDITION_MATCH);
        assertThat(changed.source()).isNull();
        assertThat(changed.missingRecommendations()).isEmpty();
    }

    private void fillCart(boolean withEggs) {
        var garlic = food(GARLIC, "깐마늘", "마늘");
        List<ProductDocument> items = withEggs ? List.of(garlic, food(FRESH_EGGS, "신선란", "계란")) : List.of(garlic);
        when(cart.getCart(user)).thenReturn(ResponseDto.ok(new CartInfo(items.stream()
            .map(p -> new CartItemInfo(p.getProductId(), p.getProductName())).toList())));
        when(products.findByIds(items.stream().map(ProductDocument::getProductId).toList())).thenReturn(items);
    }

    private void selectSoup() {
        var choice = new RecipeChoice(RecipeChoice.Status.MATCH, SOUP_ID, List.of(1), "마늘을 넣은 조랭이떡국이에요.", List.of(
            new Ingredient("마늘 1쪽", GARLIC.toString(), IngredientState.IN_CART, ""),
            new Ingredient("달걀 1개", "", IngredientState.NOT_FOUND_IN_CART, "달걀"),
            new Ingredient("조랭이떡 100g", "", IngredientState.NOT_FOUND_IN_CART, "조랭이떡")));
        when(model.callInteractive(anyString(), eq(RecipeChoice.class), eq("test"))).thenReturn(Optional.of(choice));
    }

    private void interpret(Intent intent, String target, List<String> excluded) {
        var result = new RecipeInterpretation(intent, List.of(), excluded, List.of(), List.of(), List.of(), List.of(), target);
        interpretationReply(result);
    }

    private void interpretationReply(RecipeInterpretation result) {
        when(model.call(eq(LlmCallKind.INTERACTIVE), anyString(), eq(RecipeInterpretation.class)))
            .thenReturn(Optional.of(result));
    }

    private void assertOnlyInterpretation() {
        verify(model).call(eq(LlmCallKind.INTERACTIVE), anyString(), eq(RecipeInterpretation.class));
        verifyNoMoreInteractions(model);
    }

    private static void assertEgg(RecipeRecommendResponse result, String state, String cartId) {
        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.source().recipeId()).isEqualTo(SOUP_ID);
        assertThat(result.ingredientMatches()).filteredOn(m -> m.sourceText().equals("달걀 1개"))
            .singleElement().satisfies(m -> {
                assertThat(m.state()).isEqualTo(state);
                assertThat(m.cartId()).isEqualTo(cartId);
            });
    }

    private static void assertEggCards(RecipeRecommendResponse result) {
        assertThat(result.missingRecommendations()).filteredOn(c -> c.ingredientName().equals("달걀 1개"))
            .singleElement().satisfies(c -> assertThat(c.products()).extracting(ProductSummaryResponse::productId)
                .containsExactlyInAnyOrder(TEN, FIFTEEN));
    }

    private RecipeRecommendResponse chat(String id, String... messages) throws Exception {
        return request(post(ROUTE + "/chat", user).contentType("application/json").content(
            mapper.writeValueAsString(Map.of("messages", List.of(messages), "currentRecipeId", id))));
    }

    private RecipeRecommendResponse request(MockHttpServletRequestBuilder request) throws Exception {
        byte[] json = mvc.perform(request.header("X-User-Id", user)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray();
        return mapper.treeToValue(mapper.readTree(json).get("data"), RecipeRecommendResponse.class);
    }

    private static RecipeDocument.Evidence evidence(String key, String quote) {
        return new RecipeDocument.Evidence(key, quote, "INGREDIENT");
    }

    private static ProductDocument food(UUID id, String name, String ingredient) {
        var product = new ProductDocument(id, name, UUID.randomUUID(), "SHOP_X", ingredient, 1000L, "ON_SALE",
            Instant.EPOCH, null, null);
        ReflectionTestUtils.setField(product, "normalizedIngredientName", ingredient);
        return product;
    }
}
