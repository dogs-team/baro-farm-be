package com.barofarm.ai.recommend.application;

import com.barofarm.ai.recommend.application.dto.IngredientRecommendResponse;
import com.barofarm.ai.recommend.application.dto.IngredientRecommendResponse.ConditionalProduct;
import com.barofarm.ai.recommend.application.dto.RecipeRecommendReason;
import com.barofarm.ai.recommend.application.dto.RecipeRecommendResponse;
import com.barofarm.ai.recommend.application.dto.RecipeRecommendResponse.EvidenceStep;
import com.barofarm.ai.recommend.application.dto.RecipeRecommendResponse.IngredientMatch;
import com.barofarm.ai.recommend.domain.RecipeSource;
import com.barofarm.ai.recommend.infrastructure.client.CartClient;
import com.barofarm.ai.recommend.infrastructure.client.dto.CartInfo;
import com.barofarm.ai.recommend.infrastructure.elasticsearch.RecipeSourceSearch;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.CartProduct;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.Choice;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.Ingredient;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.IngredientState;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.Intent;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.ItemState;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.PurchaseFit;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.PurchaseGroup;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.PurchaseMatch;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.Status;
import com.barofarm.ai.search.application.ProductSearchService;
import com.barofarm.ai.search.application.dto.product.ProductSummaryResponse;
import com.barofarm.ai.search.domain.ProductDocument;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 첫 추천과 후속 질문에 같은 장바구니·원문 검증을 적용한다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecipeRecommendService {
    private static final int PRODUCTS_PER_INGREDIENT = 2;
    // 다른 재료에 관한 질문은 직전 요리의 사실 조회다. 교체를 요청한 마지막 발화만 원문 제외에 쓴다.
    private static final Pattern ANOTHER_DISH = Pattern.compile(
        "다른\\s*(?:요리|레시피|메뉴)(?:로|를|을|도|는|은|가|이)?\\s*"
            + "(?:(?:하나|한\\s*가지|좀|다시)\\s*)*"
            + "(?:(?:추천해?|제안해?|부탁해?|보여|알려|찾아|골라|바꿔|만들어|해)\\s*"
            + "(?:줘요?|주세요|주실래요|줄래요?)?|(?:있|없)(?:어요?|나요?|을까요?))?"
            + "\\s*(?=$|[?？!.~…])");
    private final CartClient cartClient;
    private final ProductSearchService products;
    private final RecipeGrounding grounding;
    private final RecipeSourceSearch sources;
    private final RecommendationMetrics metrics;

    public RecipeRecommendResponse recommendFromCartWithMissing(UUID userId) {
        return recommend(userId, List.of(), null);
    }

    public RecipeRecommendResponse recommend(UUID userId, List<String> messages, String currentRecipeId) {
        RecipeRecommendResponse response;
        try {
            var cart = cartClient.getCart(userId);
            response = fromCart(cart == null ? null : cart.data(), messages, currentRecipeId);
        } catch (RuntimeException failure) {
            log.warn("장바구니 또는 레시피 원문 조회 실패", failure);
            response = RecipeRecommendResponse.empty(RecipeRecommendReason.UPSTREAM_ERROR);
        }
        metrics.recordRecipe(response.reason());
        return response;
    }

    private RecipeRecommendResponse fromCart(CartInfo cart, List<String> messages, String currentRecipeId) {
        if (cart == null || cart.items() == null || cart.items().isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.EMPTY_CART);
        }
        var ids = new LinkedHashSet<UUID>();
        for (var item : cart.items()) {
            if (item != null && item.productId() != null) {
                ids.add(item.productId());
            }
        }
        if (ids.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_ELIGIBLE_ITEMS);
        }
        var documents = new HashMap<UUID, ProductDocument>();
        products.findByIds(List.copyOf(ids)).stream()
            .forEach(doc -> documents.put(doc.getProductId(), doc));
        var actual = ids.stream().map(documents::get).filter(Objects::nonNull)
            .filter(ProductDocument::isPurchasableFood).map(RecipeRecommendService::modelProduct).toList();
        if (actual.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_ELIGIBLE_ITEMS);
        }
        var interpretation = grounding.interpret(actual, messages);
        if (interpretation.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.GENERATION_FAILED);
        }
        var intent = interpretation.get();
        if (intent.intent() == Intent.OUT_OF_SCOPE) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_CONDITION_MATCH);
        }
        if (intent.cartTerms().isEmpty()) {
            boolean identified = intent.items().stream().anyMatch(i -> i.state() == ItemState.KNOWN);
            return RecipeRecommendResponse.empty(identified
                ? RecipeRecommendReason.NO_CONDITION_MATCH : RecipeRecommendReason.NO_IDENTIFIED_INGREDIENT);
        }

        long started = System.nanoTime();
        boolean another = currentRecipeId != null && !currentRecipeId.isBlank() && !messages.isEmpty()
            && ANOTHER_DISH.matcher(messages.getLast()).find();
        List<RecipeSource> candidates;
        if (another) {
            candidates = sources.search(intent.cartTerms(), intent.excludedIngredients(), intent.requiredIngredients(),
                currentRecipeId);
        } else if (intent.intent() == Intent.CURRENT_RECIPE) {
            candidates = sources.findById(currentRecipeId).stream().toList();
        } else {
            candidates = sources.search(intent.cartTerms(), intent.excludedIngredients(), intent.requiredIngredients());
        }
        log.debug("recipe.search candidates={} elapsedMs={}", candidates.stream().map(RecipeSource::recipeId).toList(),
            (System.nanoTime() - started) / 1_000_000);
        if (candidates.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_RECIPE_MATCH);
        }
        var choice = grounding.choose(actual, messages, intent, candidates);
        if (choice.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.GENERATION_FAILED);
        }
        if (choice.get().status() == Status.NO_MATCH) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_CONDITION_MATCH);
        }
        return candidates.stream().filter(r -> r.recipeId().equals(choice.get().recipeId())).findFirst()
            .map(source -> result(source, choice.get(), intent, documents.keySet().containsAll(ids), messages))
            .orElseGet(() -> RecipeRecommendResponse.empty(RecipeRecommendReason.GENERATION_FAILED));
    }

    private RecipeRecommendResponse result(RecipeSource source, Choice choice, RecipeGrounding.Interpretation intent,
                                           boolean allProductsFound, List<String> messages) {
        // 조회되지 않은 상품이 그 재료일 수 있어, 부족하다는 판정과 구매 검색어를 함께 보류한다.
        var ingredients = choice.ingredients().stream().map(item ->
            !allProductsFound && item.state() == IngredientState.NOT_FOUND_IN_CART
                ? new Ingredient(item.sourceText(), "", IngredientState.UNCERTAIN, "") : item).toList();
        var terms = intent.items().stream().collect(Collectors.toMap(RecipeGrounding.Item::productId,
            RecipeGrounding.Item::term));
        var owned = ingredients.stream().filter(i -> i.state() == IngredientState.IN_CART)
            .map(i -> terms.get(i.cartId())).distinct().toList();
        var matches = ingredients.stream().map(i -> new IngredientMatch(i.sourceText(), i.cartId(),
            i.state().name(), i.searchTerm())).toList();
        var steps = choice.stepNumbers().stream().map(n -> new EvidenceStep(n, source.steps().get(n - 1))).toList();
        String instructions = IntStream.range(0, source.steps().size())
            .mapToObj(i -> (i + 1) + ". " + source.steps().get(i)).collect(Collectors.joining("\n"));
        // 세 제공처의 공통 필드에는 주재료 표시가 없어 기존 핵심 목록을 임의로 채우지 않는다.
        return new RecipeRecommendResponse(RecipeRecommendReason.OK, source.title(), owned, List.of(),
            purchaseCards(ingredients, messages, source.steps()), instructions,
            RecipeRecommendResponse.Source.from(source),
            source.ingredientsText(), matches, steps, choice.answer());
    }

    private List<IngredientRecommendResponse> purchaseCards(List<Ingredient> ingredients, List<String> messages,
                                                           List<String> steps) {
        var missing = ingredients.stream().filter(i -> i.state() == IngredientState.NOT_FOUND_IN_CART
            && !i.searchTerm().isBlank()).toList();
        if (missing.isEmpty()) {
            return List.of();
        }
        try {
            var hits = products.searchPurchaseCandidates(missing.stream().map(Ingredient::searchTerm).toList(),
                PRODUCTS_PER_INGREDIENT);
            var groups = new ArrayList<PurchaseGroup>();
            for (int i = 0; i < hits.size(); i++) {
                var candidates = hits.get(i).stream().filter(ProductDocument::isPurchasableFood).toList();
                if (candidates.isEmpty()) {
                    continue;
                }
                String id = "m" + (i + 1);
                var ingredient = missing.get(i);
                groups.add(new PurchaseGroup(id, ingredient.searchTerm(),
                    candidates.stream().map(RecipeRecommendService::modelProduct).toList()));
            }
            if (groups.isEmpty()) {
                return List.of();
            }
            var matches = grounding.confirmPurchases(groups, messages, steps);
            var cards = new ArrayList<IngredientRecommendResponse>();
            for (int i = 0; i < hits.size(); i++) {
                var byProductId = matches.getOrDefault("m" + (i + 1), List.of()).stream()
                    .collect(Collectors.toMap(PurchaseMatch::productId, Function.identity()));
                var direct = new ArrayList<ProductSummaryResponse>();
                var conditional = new ArrayList<ConditionalProduct>();
                for (var doc : hits.get(i)) {
                    var match = byProductId.get(doc.getProductId().toString());
                    if (match == null || !doc.isPurchasableFood()) {
                        continue;
                    }
                    var product = ProductSummaryResponse.from(doc);
                    if (match.fit() == PurchaseFit.DIRECT) {
                        direct.add(product);
                    } else {
                        conditional.add(new ConditionalProduct(product, match.note()));
                    }
                }
                if (!direct.isEmpty() || !conditional.isEmpty()) {
                    cards.add(new IngredientRecommendResponse(missing.get(i).sourceText(), direct,
                        direct.isEmpty() ? conditional : List.of()));
                }
            }
            return cards;
        } catch (RuntimeException failure) {
            log.warn("부족 재료 상품 조회 실패", failure);
            return List.of();
        }
    }

    private static CartProduct modelProduct(ProductDocument doc) {
        return new CartProduct(doc.getProductId().toString(), doc.getProductName(), doc.getProductCategoryName());
    }
}
