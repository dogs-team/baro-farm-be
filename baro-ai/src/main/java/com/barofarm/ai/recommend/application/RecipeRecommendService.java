package com.barofarm.ai.recommend.application;

import com.barofarm.ai.recommend.application.dto.IngredientRecommendResponse;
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
    /** 부족 재료 하나당 상품 검색에서 가져올 최대 후보 수. 판정을 통과한 상품만 화면에 보인다. */
    private static final int PRODUCTS_PER_INGREDIENT = 2;
    // 다른 재료에 관한 질문은 직전 요리의 사실 조회다. 교체를 요청한 마지막 발화만 원문 제외에 쓴다.
    private static final Pattern ANOTHER_DISH = Pattern.compile(
        "다른\\s*(?:요리|레시피|메뉴)(?:로|를|을|도|는|은|가|이)?\\s*"
            + "(?:(?:하나|한\\s*가지|좀|다시)\\s*)*"
            + "(?:(?:추천해?|제안해?|부탁해?|보여|알려|찾아|골라|바꿔|만들어|해)\\s*"
            + "(?:줘요?|주세요|주실래요|줄래요?)?|(?:있|없)(?:어요?|나요?|을까요?))?"
            + "\\s*(?=$|[?？!.~…])");

    /** 현재 사용자가 담은 상품 ID를 쇼핑 서비스에서 읽는다. */
    private final CartClient cartClient;

    /** 장바구니 상품의 판매 정보와 부족 재료의 구매 후보를 상품 색인에서 읽는다. */
    private final ProductSearchService products;

    /** 판매명·원문·사용자 발화를 대조해 모델의 재료 판정과 원문 선택을 검증한다. */
    private final RecipeGrounding grounding;

    /** 재료로 원문을 검색하거나 직전 레시피 ID로 같은 원문을 다시 읽는다. */
    private final RecipeSourceSearch sources;

    /** 레시피 요청이 끝날 때 최종 결과 사유를 한 번 기록한다. */
    private final RecommendationMetrics metrics;

    /** 대화가 없는 첫 추천을 시작한다. 현재 장바구니로 고른 원문과 확인된 부족 재료의 구매 후보를 반환한다. */
    public RecipeRecommendResponse recommendFromCartWithMissing(UUID userId) {
        return recommend(userId, List.of(), null);
    }

    /**
     * 호출할 때마다 최신 장바구니를 읽어 첫 추천과 후속 질문을 처리한다.
     *
     * @param userId 장바구니 소유자
     * @param messages 오래된 것부터 정렬된 사용자 발화. 첫 추천에서는 빈 목록
     * @param currentRecipeId 직전에 보여 준 원문의 ID. 첫 추천에서는 null
     * @return 선택한 레시피 또는 추천을 제공하지 못한 사유가 담긴 응답
     */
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

    /** 장바구니에서 사용할 상품을 확인하고, 사용자 조건에 따라 원문을 검색한 뒤 검증된 한 편을 응답으로 만든다. */
    private RecipeRecommendResponse fromCart(CartInfo cart, List<String> messages, String currentRecipeId) {
        if (cart == null || cart.items() == null || cart.items().isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.EMPTY_CART);
        }
        // 1. 장바구니 순서대로 상품 ID를 모은다. 같은 상품을 여러 번 담아도 한 번만 조회한다.
        var ids = new LinkedHashSet<UUID>();
        for (var item : cart.items()) {
            if (item != null && item.productId() != null) {
                ids.add(item.productId());
            }
        }
        if (ids.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_ELIGIBLE_ITEMS);
        }
        // 2. 상품을 한 번에 조회하고, 지금 구매할 수 있는 식품만 모델에 보낸다.
        var documents = new HashMap<UUID, ProductDocument>();
        products.findByIds(List.copyOf(ids)).stream()
            .forEach(doc -> documents.put(doc.getProductId(), doc));
        var actual = ids.stream().map(documents::get).filter(Objects::nonNull)
            .filter(ProductDocument::isPurchasableFood).map(RecipeRecommendService::modelProduct).toList();
        if (actual.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_ELIGIBLE_ITEMS);
        }
        // 3. 판매명과 발화에서 쓸 재료를 정한다. 식별 실패와 사용자가 모든 재료를 제외한 경우를 구분한다.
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
        // 4. 요리 교체 요청이면 직전 원문을 빼고 검색한다. 현재 요리에 관한 질문이면 그 원문을 다시 읽는다.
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
        // 5. 후보 중 조건에 맞는 원문을 선택하고, 검증된 원문과 재료로 응답을 만든다.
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

    /**
     * 선택한 원문에서 조리법과 근거 단계를 읽어 응답을 만든다.
     *
     * @param allProductsFound 요청한 장바구니 상품 ID를 상품 색인에서 모두 찾았는지 여부
     */
    private RecipeRecommendResponse result(RecipeSource source, Choice choice, RecipeGrounding.Interpretation intent,
                                           boolean allProductsFound, List<String> messages) {
        // 1. 조회되지 않은 상품이 있으면 부족하다고 판정한 재료를 미확인으로 바꾸고 구매 검색어를 비운다.
        var ingredients = choice.ingredients().stream().map(item ->
            !allProductsFound && item.state() == IngredientState.NOT_FOUND_IN_CART
                ? new Ingredient(item.sourceText(), "", IngredientState.UNCERTAIN, "") : item).toList();
        // 2. 장바구니 상품 ID를 재료명에 연결해 보유 재료 목록과 원문 재료별 상태를 만든다.
        var terms = intent.items().stream().collect(Collectors.toMap(RecipeGrounding.Item::productId,
            RecipeGrounding.Item::term));
        var owned = ingredients.stream().filter(i -> i.state() == IngredientState.IN_CART)
            .map(i -> terms.get(i.cartId())).distinct().toList();
        var matches = ingredients.stream().map(i -> new IngredientMatch(i.sourceText(), i.cartId(),
            i.state().name(), i.searchTerm())).toList();
        // 3. 선택한 근거 단계와 전체 조리법을 원문에서 가져온다. 근거 번호는 1부터 센다.
        var steps = choice.stepNumbers().stream().map(n -> new EvidenceStep(n, source.steps().get(n - 1))).toList();
        String instructions = IntStream.range(0, source.steps().size())
            .mapToObj(i -> (i + 1) + ". " + source.steps().get(i)).collect(Collectors.joining("\n"));
        // 세 제공처의 공통 필드에는 주재료 표시가 없어 기존 핵심 목록을 임의로 채우지 않는다.
        return new RecipeRecommendResponse(RecipeRecommendReason.OK, source.title(), owned, List.of(),
            purchaseCards(ingredients, messages, source.steps()), instructions,
            RecipeRecommendResponse.Source.from(source),
            source.ingredientsText(), matches, steps, choice.answer());
    }

    /** 부족 재료별로 검색하고 판매명 근거가 확인된 상품만 검색 순서대로 묶는다. 후보가 없거나 조회가 실패하면 빈 목록을 반환한다. */
    private List<IngredientRecommendResponse> purchaseCards(List<Ingredient> ingredients, List<String> messages,
                                                           List<String> steps) {
        // 1. 장바구니에 없다고 확인했고 구매 검색어가 있는 재료만 고른다.
        var missing = ingredients.stream().filter(i -> i.state() == IngredientState.NOT_FOUND_IN_CART
            && !i.searchTerm().isBlank()).toList();
        if (missing.isEmpty()) {
            return List.of();
        }
        try {
            // 2. 재료별 상품 후보를 한 번에 조회하고, 판매 가능한 식품을 원래 검색 순번으로 묶는다.
            var hits = products.searchPurchaseCandidates(missing.stream().map(Ingredient::searchTerm).toList(),
                PRODUCTS_PER_INGREDIENT);
            var groups = new ArrayList<PurchaseGroup>();
            for (int i = 0; i < hits.size(); i++) {
                var candidates = hits.get(i).stream().filter(ProductDocument::isPurchasableFood).toList();
                if (candidates.isEmpty()) {
                    continue;
                }
                // 검색 결과에서 빈 그룹을 건너뛰어도 원래 재료를 찾을 수 있게 검색 순번으로 ID를 만든다.
                String id = "m" + (i + 1);
                var ingredient = missing.get(i);
                groups.add(new PurchaseGroup(id, ingredient.searchTerm(),
                    candidates.stream().map(RecipeRecommendService::modelProduct).toList()));
            }
            if (groups.isEmpty()) {
                return List.of();
            }
            // 3. 조리 단계와 사용자가 요청한 구매 형태에 맞는지 후보별로 확인한다.
            var matches = grounding.confirmPurchases(groups, messages, steps);
            // 4. 확인된 상품 ID를 원래 검색 순서에 맞춰 담고, 후보가 남은 재료만 카드로 내보낸다.
            var cards = new ArrayList<IngredientRecommendResponse>();
            for (int i = 0; i < hits.size(); i++) {
                var selectedIds = matches.getOrDefault("m" + (i + 1), List.of()).stream()
                    .map(PurchaseMatch::productId).collect(Collectors.toSet());
                var selected = hits.get(i).stream().filter(ProductDocument::isPurchasableFood)
                    .filter(doc -> selectedIds.contains(doc.getProductId().toString()))
                    .map(ProductSummaryResponse::from).toList();
                if (log.isDebugEnabled()) {
                    log.debug("recipe.purchase group=m{} candidates={} shown={}", i + 1,
                        hits.get(i).stream().map(ProductDocument::getProductId).toList(),
                        selected.stream().map(ProductSummaryResponse::productId).toList());
                }
                if (!selected.isEmpty()) {
                    cards.add(new IngredientRecommendResponse(missing.get(i).sourceText(), selected));
                }
            }
            return cards;
        } catch (RuntimeException failure) {
            log.warn("부족 재료 상품 조회 실패", failure);
            return List.of();
        }
    }

    /** 문서에서 모델이 상품을 식별하는 데 쓸 ID·판매명·쇼핑 분류명만 꺼낸다. */
    private static CartProduct modelProduct(ProductDocument doc) {
        return new CartProduct(doc.getProductId().toString(), doc.getProductName(), doc.getProductCategoryName());
    }
}
