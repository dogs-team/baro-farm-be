package com.barofarm.ai.recipe.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.client.CartClient;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.CartInfo;
import com.barofarm.ai.recipe.dto.CartItemInfo;
import com.barofarm.ai.recipe.dto.RecipeRecommendReason;
import com.barofarm.ai.recipe.dto.RecipeRecommendResponse;
import com.barofarm.ai.recipe.dto.RecipeRequest;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.barofarm.ai.recipe.schema.RecipeChoice.Status;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import com.barofarm.ai.recipe.schema.SourceSelection;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.service.ProductSearchService;
import com.barofarm.dto.ResponseDto;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

/** 외부 응답을 고정하고 감자국 추천부터 부족 재료의 구매 카드까지 검증한다. */
class RecipeRecommendationFlowTest {
    private static final RecipeDocument SOUP = new RecipeDocument("R", "감자국", "감자 1개, 새우젓 1큰술",
        List.of("감자를 썬다.", "새우젓을 넣고 끓인다."), "local", "시험", "mfds", "abc", 1, null, null,
        "recipe-ko-v3", List.of("감자", "새우젓"), List.of(), List.of(
            new RecipeDocument.Evidence("감자", "감자 1개", "INGREDIENT"),
            new RecipeDocument.Evidence("새우젓", "새우젓 1큰술", "INGREDIENT")), List.of());
    private static final SourceSelection MATCH = new SourceSelection(Status.MATCH, "R", List.of(2), "감자국이에요.");

    private final UUID userId = UUID.randomUUID();
    private final UUID potatoProductId = UUID.randomUUID();
    private final CartItemInfo potatoItem = new CartItemInfo(UUID.randomUUID(), potatoProductId, "감자");
    private final ProductDocument indexedPotato = product(potatoProductId, "감자", "감자", "ON_SALE");
    private final CartClient cart = mock(CartClient.class);
    private final ProductSearchService products = mock(ProductSearchService.class);
    private final RecipeRepository recipes = mock(RecipeRepository.class);
    private final LlmGateway model = mock(LlmGateway.class);

    enum OtherItem { UNIDENTIFIED, MISSING, SOLD_OUT }

    @ParameterizedTest
    @EnumSource(OtherItem.class)
    @DisplayName("감자 외에 식별할 수 없는 항목이 있으면 새우젓은 미확인으로 남기고 구매 조회를 생략한다")
    void incompleteCartKeepsRecipeWithoutPurchases(OtherItem state) {
        UUID otherProductId = UUID.randomUUID();
        String productName = state == OtherItem.SOLD_OUT ? "새우젓" : "혼합 꾸러미";
        var secondItem = new CartItemInfo(UUID.randomUUID(), otherProductId, productName);
        var documents = switch (state) {
            case UNIDENTIFIED -> List.of(indexedPotato, product(otherProductId, "혼합 꾸러미", null, "ON_SALE"));
            case MISSING -> List.of(indexedPotato);
            case SOLD_OUT -> List.of(indexedPotato, product(otherProductId, "새우젓", "새우젓", "SOLD_OUT"));
        };
        when(products.findByIds(List.of(potatoProductId, otherProductId))).thenReturn(documents);

        var result = recommend(List.of(potatoItem, secondItem), IngredientAliases.EMPTY, Optional.of(MATCH));

        // 응답은 셋 다 미확인이지만, 판매 중인 꾸러미만 모델에 전달해야 한다.
        var interpretationPrompt = ArgumentCaptor.forClass(String.class);
        verify(model).call(eq(LlmCallKind.INTERACTIVE), interpretationPrompt.capture(), eq(RecipeInterpretation.class));
        if (state == OtherItem.UNIDENTIFIED) {
            assertThat(interpretationPrompt.getValue()).contains(otherProductId.toString(), "UNKNOWN");
        } else {
            assertThat(interpretationPrompt.getValue()).doesNotContain(otherProductId.toString());
        }
        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.source().recipeId()).isEqualTo("R");
        assertThat(result.unknownItemIds()).containsExactly(secondItem.itemId());
        assertThat(result.cartUsed()).containsExactly("감자");
        assertThat(result.ingredientMatches()).containsExactly(
            new RecipeRecommendResponse.IngredientMatch("감자 1개", potatoProductId.toString(), "IN_CART", ""),
            new RecipeRecommendResponse.IngredientMatch("새우젓 1큰술", "", "UNCERTAIN", ""));
        assertThat(result.missingRecommendations()).isEmpty();
        verify(products).findByIds(List.of(potatoProductId, otherProductId));
        verifyNoMoreInteractions(products);
    }

    @Test
    @DisplayName("같은 상품의 두 항목은 한 번만 조회하고 확인된 부족 재료만 구매 카드로 연결한다")
    void repeatedProductIdCountsOnce() {
        UUID shrimpProductId = UUID.randomUUID();
        var secondItem = new CartItemInfo(UUID.randomUUID(), potatoProductId, "감자");
        when(products.findByIds(List.of(potatoProductId))).thenReturn(List.of(indexedPotato));
        var shrimp = product(shrimpProductId, "저염 새우젓", "새우젓", "ON_SALE");
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenReturn(List.of(List.of(shrimp)));

        var result = recommend(List.of(potatoItem, secondItem), IngredientAliases.EMPTY, Optional.of(MATCH));

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.cartUsed()).containsExactly("감자");
        assertThat(result.unknownItemIds()).isEmpty();
        assertThat(result.ingredientMatches()).extracting(RecipeRecommendResponse.IngredientMatch::state)
            .containsExactly("IN_CART", "NOT_FOUND_IN_CART");
        assertThat(result.missingRecommendations()).singleElement().satisfies(card -> {
            assertThat(card.ingredientName()).isEqualTo("새우젓 1큰술");
            assertThat(card.products()).extracting(product -> product.productId()).containsExactly(shrimpProductId);
        });
        verify(products).findByIds(List.of(potatoProductId));
        verify(products).searchPurchaseCandidates(List.of("새우젓"), 2);
        verifyNoMoreInteractions(products);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("서로 다른 감자 상품만 두 개면 보유 상품 하나를 확정하지 못해 원문 선택이 실패한다")
    void ambiguousProductIdsRejectChoice(boolean dictionaryEnabled) {
        UUID secondPotatoId = UUID.randomUUID();
        var secondItem = new CartItemInfo(UUID.randomUUID(), secondPotatoId, "햇감자");
        var aliases = dictionaryEnabled ? new IngredientAliases(1, List.of()) : IngredientAliases.EMPTY;
        when(products.findByIds(List.of(potatoProductId, secondPotatoId)))
            .thenReturn(List.of(indexedPotato, product(secondPotatoId, "햇감자", "감자", "ON_SALE")));

        var result = recommend(List.of(potatoItem, secondItem), aliases, Optional.of(MATCH));

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.GENERATION_FAILED);
        assertThat(result.source()).isNull();
        assertThat(result.missingRecommendations()).isEmpty();
        verify(products).findByIds(List.of(potatoProductId, secondPotatoId));
        verifyNoMoreInteractions(products);
    }

    @Test
    @DisplayName("구매 후보 조회가 실패해도 선택한 원문과 근거 단계, 부족 판정을 유지한다")
    void purchaseFailurePreservesSource() {
        when(products.findByIds(List.of(potatoProductId))).thenReturn(List.of(indexedPotato));
        when(products.searchPurchaseCandidates(List.of("새우젓"), 2)).thenThrow(new IllegalStateException());

        var result = recommend(List.of(potatoItem), IngredientAliases.EMPTY, Optional.of(MATCH));

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.source().recipeId()).isEqualTo("R");
        assertThat(result.evidenceSteps()).containsExactly(new RecipeRecommendResponse.EvidenceStep(2, "새우젓을 넣고 끓인다."));
        assertThat(result.ingredientMatches()).contains(
            new RecipeRecommendResponse.IngredientMatch("새우젓 1큰술", "", "NOT_FOUND_IN_CART", "새우젓"));
        assertThat(result.missingRecommendations()).isEmpty();
        verify(products).searchPurchaseCandidates(List.of("새우젓"), 2);
    }

    enum SelectionCase { UNKNOWN_ID, OUT_OF_RANGE, DUPLICATE_STEP, EMPTY_RESPONSE, NO_MATCH }

    @ParameterizedTest
    @EnumSource(SelectionCase.class)
    @DisplayName("정상적인 선택 보류와 모델 응답 오류를 구분하고 모두 구매 조회를 생략한다")
    void rejectedSelectionSkipsPurchases(SelectionCase scenario) {
        when(products.findByIds(List.of(potatoProductId))).thenReturn(List.of(indexedPotato));
        SourceSelection selection = switch (scenario) {
            case UNKNOWN_ID -> new SourceSelection(Status.MATCH, "X", List.of(1), MATCH.answer());
            case OUT_OF_RANGE -> new SourceSelection(Status.MATCH, "R", List.of(3), MATCH.answer());
            case DUPLICATE_STEP -> new SourceSelection(Status.MATCH, "R", List.of(1, 1), MATCH.answer());
            case EMPTY_RESPONSE -> null;
            case NO_MATCH -> new SourceSelection(Status.NO_MATCH, "", List.of(), "");
        };

        var result = recommend(List.of(potatoItem), IngredientAliases.EMPTY, Optional.ofNullable(selection));

        if (scenario == SelectionCase.NO_MATCH) {
            assertThat(result.reason()).isEqualTo(RecipeRecommendReason.NO_CONDITION_MATCH);
        } else {
            assertThat(result.reason()).isEqualTo(RecipeRecommendReason.GENERATION_FAILED);
        }
        assertThat(result.source()).isNull();
        assertThat(result.evidenceSteps()).isEmpty();
        assertThat(result.missingRecommendations()).isEmpty();
        verify(products).findByIds(List.of(potatoProductId));
        verifyNoMoreInteractions(products);
    }

    /** 조건 해석과 원문 선택이 각각 한 번만 호출되는지 함께 검증한다. */
    private RecipeRecommendResponse recommend(List<CartItemInfo> items, IngredientAliases aliases,
                                               Optional<SourceSelection> selection) {
        when(cart.getCart(userId)).thenReturn(ResponseDto.ok(new CartInfo(items)));
        var intent = new RecipeInterpretation(Intent.RECOMMEND, List.of(), List.of(), List.of(), List.of(), List.of());
        when(model.call(eq(LlmCallKind.INTERACTIVE), anyString(), eq(RecipeInterpretation.class)))
            .thenReturn(Optional.of(intent));
        when(recipes.searchPublic(List.of("감자"), List.of(), List.of(), aliases, "")).thenReturn(List.of(SOUP));
        when(model.callInteractive(anyString(), eq(SourceSelection.class), eq("test"))).thenReturn(selection);
        var service = new RecipeRecommendService(cart, products, new RecipeAiService(model, "test"), recipes,
            new RecommendationMetrics(new SimpleMeterRegistry()), () -> aliases);

        var result = service.recommend(userId, new RecipeRequest("요리 추천해 줘"));

        verify(cart).getCart(userId);
        verify(model).call(eq(LlmCallKind.INTERACTIVE), anyString(), eq(RecipeInterpretation.class));
        verify(model).callInteractive(anyString(), eq(SourceSelection.class), eq("test"));
        verifyNoMoreInteractions(cart, model);
        return result;
    }

    private static ProductDocument product(UUID id, String name, String ingredient, String status) {
        var doc = new ProductDocument(id, name, UUID.randomUUID(), "SHOP_X", "식품", 1000L, status,
            Instant.EPOCH, null, null);
        ReflectionTestUtils.setField(doc, "normalizedIngredientName", ingredient);
        return doc;
    }
}
