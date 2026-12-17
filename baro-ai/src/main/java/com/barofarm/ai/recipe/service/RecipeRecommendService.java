package com.barofarm.ai.recipe.service;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.client.CartClient;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.CartInfo;
import com.barofarm.ai.recipe.dto.CartItemInfo;
import com.barofarm.ai.recipe.dto.IngredientRecommendResponse;
import com.barofarm.ai.recipe.dto.RecipeRecommendReason;
import com.barofarm.ai.recipe.dto.RecipeRecommendResponse;
import com.barofarm.ai.recipe.dto.RecipeRequest;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.barofarm.ai.recipe.schema.RecipeChoice;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeChoice.Status;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.ItemState;
import com.barofarm.ai.search.service.ProductSearchService;
import com.barofarm.exception.CustomException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 장바구니와 요청에 맞는 요리 한 편을 고르고 부족한 재료에 구매 가능한 상품을 연결한다. */
@Slf4j
@Service
public class RecipeRecommendService {
    private final CartClient cartClient;
    private final RecipePurchaseService purchases;
    private final RecipeAiService recipeAiService;
    private final RecipeRepository recipeRepository;
    private final RecommendationMetrics metrics;
    private final Supplier<IngredientAliases> dictionary;

    public RecipeRecommendService(CartClient cart, ProductSearchService products, RecipeAiService recipeAiService,
                                  RecipeRepository recipeRepository, RecommendationMetrics metrics) {
        this(cart, products, recipeAiService, recipeRepository, metrics, () -> IngredientAliases.EMPTY);
    }

    /** 사전을 직접 보관하면 서버 시작 후 반영된 동의어를 놓치므로 요청마다 최신 사전을 받는다. */
    @Autowired
    public RecipeRecommendService(CartClient cart, ProductSearchService products, RecipeAiService recipeAiService,
                                  RecipeRepository recipeRepository, RecommendationMetrics metrics,
                                  Supplier<IngredientAliases> aliases) {
        this.cartClient = cart;
        this.purchases = new RecipePurchaseService(products);
        this.recipeAiService = recipeAiService;
        this.recipeRepository = recipeRepository;
        this.metrics = metrics;
        this.dictionary = aliases;
    }

    /** 장바구니에 맞는 요리를 추천한다. 추천할 수 없으면 응답의 reason에 사유를 담는다. */
    public RecipeRecommendResponse recommend(UUID userId, RecipeRequest request) {
        RecipeRecommendResponse response;
        try {
            List<CartItemInfo> cart = loadCart(userId);
            String query = request.query().strip();
            // 검색할 때와 상품을 고를 때 동의어가 달라지지 않도록 요청마다 사전을 한 번만 읽는다.
            IngredientAliases aliases = dictionary.get();
            response = fromCart(cart, query, aliases);
        } catch (CustomException failure) {
            // 요청 오류의 HTTP 상태가 유지되도록 공통 예외 처리기에 넘긴다.
            throw failure;
        } catch (RuntimeException failure) {
            // 조회 실패를 빈 장바구니나 검색 결과 없음으로 안내하지 않도록 별도 사유를 반환한다.
            log.warn("장바구니 또는 원문 조회 실패", failure);
            response = RecipeRecommendResponse.empty(RecipeRecommendReason.UPSTREAM_ERROR);
        }
        metrics.recordRecipe(response.reason());
        return response;
    }

    private List<CartItemInfo> loadCart(UUID userId) {
        CartInfo cart = cartClient.getCart(userId).data();
        if (cart == null || cart.items() == null) {
            return List.of();
        }
        return cart.items();
    }

    private RecipeRecommendResponse fromCart(List<CartItemInfo> cart, String query, IngredientAliases aliases) {
        if (cart.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.EMPTY_CART);
        }

        List<UUID> productIds = collectProductIds(cart);
        if (productIds.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_ELIGIBLE_ITEMS);
        }

        List<CartProduct> cartProducts = purchases.findPurchasableCartProducts(productIds);
        CartIngredients basket = CartIngredients.from(cart, cartProducts, aliases);
        List<UUID> unknownItemIds = basket.unidentifiedCartItemIds();
        if (basket.ingredientNames().isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_IDENTIFIED_INGREDIENT, unknownItemIds);
        }

        Optional<RecipeInterpretation> interpretation = recipeAiService.interpretSingle(cartProducts, query);
        if (interpretation.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.GENERATION_FAILED, unknownItemIds);
        }
        RecipeInterpretation intent = interpretation.get();
        if (intent.intent() == Intent.OUT_OF_SCOPE) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_CONDITION_MATCH, unknownItemIds);
        }

        // 같은 상품의 옵션을 여러 개 담을 수 있어 상품 수는 중복을 뺀 ID 수와 비교한다.
        boolean everyItemHasProductId = cart.stream().allMatch(item -> item.productId() != null);
        boolean allProductsAvailable = everyItemHasProductId && cartProducts.size() == productIds.size();

        // 혼합 꾸러미처럼 상품은 조회했어도 내용물을 모르면 다른 재료가 없다고 단정할 수 없다.
        boolean allIngredientsKnown = allProductsAvailable
            && intent.items().stream().allMatch(item -> item.state() == ItemState.KNOWN);

        List<String> searchTerms = basket.searchableIngredientNames(intent);
        if (searchTerms.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_CONDITION_MATCH, unknownItemIds);
        }

        List<RecipeDocument> searchResults = searchRecipes(searchTerms, intent, aliases);
        if (searchResults.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_RECIPE_MATCH, unknownItemIds);
        }
        List<RecipeDocument> candidates = basket.usableRecipes(searchResults, intent);
        if (candidates.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_CONDITION_MATCH, unknownItemIds);
        }

        Optional<RecipeChoice> selection = chooseRecipe(cartProducts, query, intent, candidates,
            allIngredientsKnown, aliases);
        if (selection.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.GENERATION_FAILED, unknownItemIds);
        }
        RecipeChoice choice = selection.get();
        // 조건에 맞는 요리가 없다는 정상적인 판단은 호출 실패와 구분한다.
        if (choice.status() == Status.NO_MATCH) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_CONDITION_MATCH, unknownItemIds);
        }

        for (RecipeDocument source : candidates) {
            if (!source.recipeId().equals(choice.recipeId())) {
                continue;
            }
            List<Ingredient> ingredients = resolveIngredientStates(choice.ingredients(), allProductsAvailable);
            List<IngredientRecommendResponse> cards = purchases.purchaseCards(ingredients, source, aliases);
            return RecipeResponseAssembler.assemble(source, choice, intent, ingredients, cards, basket);
        }
        return RecipeRecommendResponse.empty(RecipeRecommendReason.GENERATION_FAILED, unknownItemIds);
    }

    private Optional<RecipeChoice> chooseRecipe(List<CartProduct> cart, String query, RecipeInterpretation intent,
            List<RecipeDocument> candidates, boolean allIngredientsKnown, IngredientAliases aliases) {
        List<String> messages = List.of(query);
        if (aliases.version() == 0) {
            return recipeAiService.choose(cart, messages, intent, candidates, allIngredientsKnown);
        }
        return recipeAiService.choose(cart, messages, intent, candidates, allIngredientsKnown, aliases);
    }

    /** 같은 상품은 한 번만 조회한다. 상품 ID는 장바구니 응답에 처음 나온 순서대로 남긴다. */
    private static List<UUID> collectProductIds(List<CartItemInfo> cart) {
        Set<UUID> productIds = new LinkedHashSet<>();
        for (CartItemInfo item : cart) {
            if (item.productId() != null) {
                productIds.add(item.productId());
            }
        }
        return List.copyOf(productIds);
    }

    private List<RecipeDocument> searchRecipes(List<String> searchTerms, RecipeInterpretation intent,
                                               IngredientAliases aliases) {
        long started = System.nanoTime();
        List<RecipeDocument> candidates = recipeRepository.searchPublic(searchTerms, intent.excludedIngredients(),
            intent.requiredIngredients(), aliases, intent.semanticQuery());
        log.debug("recipe.search candidates={} elapsedMs={}",
            candidates.stream().map(RecipeDocument::recipeId).toList(), (System.nanoTime() - started) / 1_000_000);
        return candidates;
    }

    /** 조회되지 않은 상품에 필요한 재료가 있을 수 있어, 부족하다고 판정한 재료를 모두 미확인으로 바꾼다. */
    private static List<Ingredient> resolveIngredientStates(List<Ingredient> ingredients,
            boolean allProductsAvailable) {
        if (allProductsAvailable) {
            return ingredients;
        }

        List<Ingredient> resolved = new ArrayList<>();
        for (Ingredient ingredient : ingredients) {
            if (ingredient.state() == IngredientState.NOT_FOUND_IN_CART) {
                resolved.add(new Ingredient(ingredient.sourceText(), "", IngredientState.UNCERTAIN, ""));
            } else {
                resolved.add(ingredient);
            }
        }
        return resolved;
    }
}
