package com.barofarm.ai.recipe.service;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.client.CartClient;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.IngredientRecommendResponse;
import com.barofarm.ai.recipe.dto.RecipeRecommendReason;
import com.barofarm.ai.recipe.dto.RecipeRecommendResponse;
import com.barofarm.ai.recipe.dto.RecipeRecommendResponse.EvidenceStep;
import com.barofarm.ai.recipe.dto.RecipeRecommendResponse.IngredientMatch;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.barofarm.ai.recipe.schema.PurchaseGroup;
import com.barofarm.ai.recipe.schema.PurchaseGroup.PurchaseMatch;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 첫 추천과 후속 질문에 같은 장바구니·원문 검증을 적용한다. */
@Slf4j
@Service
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
    private final RecipeAiService recipeAiService;

    /** 재료로 원문을 검색하거나 직전 레시피 ID로 같은 원문을 다시 읽는다. */
    private final RecipeRepository recipeRepository;

    /** 레시피 요청이 끝날 때 최종 결과 사유를 한 번 기록한다. */
    private final RecommendationMetrics metrics;

    private final Supplier<IngredientAliases> dictionary;

    public RecipeRecommendService(CartClient cart, ProductSearchService products, RecipeAiService recipeAiService,
                                  RecipeRepository recipeRepository, RecommendationMetrics metrics) {
        this(cart, products, recipeAiService, recipeRepository, metrics, () -> IngredientAliases.EMPTY);
    }

    @Autowired
    public RecipeRecommendService(CartClient cart, ProductSearchService products, RecipeAiService recipeAiService,
                                  RecipeRepository recipeRepository, RecommendationMetrics metrics,
                                  Supplier<IngredientAliases> aliases) {
        this.cartClient = cart;
        this.products = products;
        this.recipeAiService = recipeAiService;
        this.recipeRepository = recipeRepository;
        this.metrics = metrics;
        this.dictionary = aliases;
    }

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
            var aliases = dictionary.get();
            response = fromCart(cartClient.productIds(userId), messages, currentRecipeId, aliases);
        } catch (RuntimeException failure) {
            log.warn("장바구니 또는 레시피 원문 조회 실패", failure);
            response = RecipeRecommendResponse.empty(RecipeRecommendReason.UPSTREAM_ERROR);
        }
        metrics.recordRecipe(response.reason());
        return response;
    }

    /** 장바구니에서 사용할 상품을 확인하고, 사용자 조건에 따라 원문을 검색한 뒤 검증된 한 편을 응답으로 만든다. */
    private RecipeRecommendResponse fromCart(List<UUID> cart, List<String> messages, String currentRecipeId,
                                              IngredientAliases aliases) {
        if (cart == null || cart.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.EMPTY_CART);
        }
        // 1. 장바구니 순서대로 상품 ID를 모은다. 같은 상품을 여러 번 담아도 한 번만 조회한다.
        var ids = new LinkedHashSet<UUID>();
        cart.stream().filter(Objects::nonNull).forEach(ids::add);
        if (ids.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_ELIGIBLE_ITEMS);
        }
        // 재료명이 미확인인 판매 상품도 남겨 모델이 장바구니를 완전히 식별했다고 가정하지 않게 한다.
        var documents = new HashMap<UUID, ProductDocument>();
        products.findByIds(List.copyOf(ids)).stream()
            .forEach(doc -> documents.put(doc.getProductId(), doc));
        var actual = ids.stream().map(documents::get).filter(Objects::nonNull)
            .filter(ProductDocument::isPurchasable).map(RecipeRecommendService::modelProduct).toList();
        if (actual.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_ELIGIBLE_ITEMS);
        }
        // 2. 첫 추천에는 저장된 재료명을 쓰고, 후속 질문이 있으면 발화에서 조건을 읽는다.
        var interpretation = recipeAiService.interpret(actual, messages);
        if (interpretation.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.GENERATION_FAILED);
        }
        var intent = interpretation.get();
        log.debug("recipe.intent type={} purchaseTarget={}", intent.intent(), intent.purchaseTarget());
        if (intent.intent() == Intent.OUT_OF_SCOPE) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_CONDITION_MATCH);
        }
        boolean cartWasLoaded = cart.stream().noneMatch(Objects::isNull) && documents.keySet().containsAll(ids);
        boolean fullyClassifiedCart = cartWasLoaded && actual.size() == ids.size()
            && intent.items().stream().allMatch(item -> item.state() == ItemState.KNOWN);
        boolean another = currentRecipeId != null && !currentRecipeId.isBlank() && !messages.isEmpty()
            && (intent.intent() == Intent.ANOTHER_RECIPE || ANOTHER_DISH.matcher(messages.getLast()).find());
        // 3. 현재 요리의 재료만 물어본 경우에는 새 요리를 고르지 않고 해당 원문에서 답한다.
        if (!another && intent.isIngredientLookup()) {
            if (currentRecipeId == null || currentRecipeId.isBlank()) {
                return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_RECIPE_MATCH);
            }
            return recipeRepository.findById(currentRecipeId).map(source -> {
                if (RecipeChoiceValidator.conflictsWithConditions(source, intent, aliases)
                    || (aliases.version() > 0 && fullyClassifiedCart
                        && !hasUsableCartIngredient(source, actual, aliases))) {
                    return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_CONDITION_MATCH);
                }
                var lookup = CurrentRecipeIngredients.lookup(source, intent, actual, fullyClassifiedCart, aliases);
                return response(source, intent, lookup.all(), List.of(), lookup.answer(),
                    purchaseCards(lookup.requested(), List.of(), source, aliases));
            }).orElseGet(() -> RecipeRecommendResponse.empty(RecipeRecommendReason.NO_RECIPE_MATCH));
        }
        var cartTerms = intent.cartTerms().stream().filter(name -> intent.excludedIngredients().stream()
            .noneMatch(excluded -> aliases.matches(name, excluded))).toList();
        if (cartTerms.isEmpty()) {
            boolean identified = intent.items().stream().anyMatch(i -> i.state() == ItemState.KNOWN);
            return RecipeRecommendResponse.empty(identified
                ? RecipeRecommendReason.NO_CONDITION_MATCH : RecipeRecommendReason.NO_IDENTIFIED_INGREDIENT);
        }

        long started = System.nanoTime();
        // 4. 요리 교체 요청이면 직전 원문을 빼고 검색한다. 현재 요리에 관한 질문이면 그 원문을 다시 읽는다.
        List<RecipeDocument> candidates;
        if (!another && intent.intent() == Intent.CURRENT_RECIPE) {
            candidates = recipeRepository.findById(currentRecipeId).stream().toList();
        } else {
            String excludedId = another ? currentRecipeId : null;
            candidates = aliases.version() == 0
                ? recipeRepository.search(cartTerms, intent.excludedIngredients(), intent.requiredIngredients(),
                    excludedId)
                : recipeRepository.search(cartTerms, intent.excludedIngredients(), intent.requiredIngredients(),
                    excludedId, aliases);
        }
        log.debug("recipe.search candidates={} elapsedMs={}",
            candidates.stream().map(RecipeDocument::recipeId).toList(),
            (System.nanoTime() - started) / 1_000_000);
        if (candidates.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_RECIPE_MATCH);
        }
        // 5. 후보 중 조건에 맞는 원문을 선택하고, 검증된 원문과 재료로 응답을 만든다.
        if (aliases.version() > 0 && fullyClassifiedCart) {
            candidates = candidates.stream().filter(source -> hasUsableCartIngredient(source, actual, aliases))
                .toList();
            if (candidates.isEmpty()) {
                return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_CONDITION_MATCH);
            }
        }
        var choice = aliases.version() == 0
            ? recipeAiService.choose(actual, messages, intent, candidates, fullyClassifiedCart)
            : recipeAiService.choose(actual, messages, intent, candidates, fullyClassifiedCart, aliases);
        if (choice.isEmpty()) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.GENERATION_FAILED);
        }
        if (choice.get().status() == Status.NO_MATCH) {
            return RecipeRecommendResponse.empty(RecipeRecommendReason.NO_CONDITION_MATCH);
        }
        return candidates.stream().filter(r -> r.recipeId().equals(choice.get().recipeId())).findFirst()
            .map(source -> result(source, choice.get(), intent, cartWasLoaded, messages, aliases))
            .orElseGet(() -> RecipeRecommendResponse.empty(RecipeRecommendReason.GENERATION_FAILED));
    }

    private static boolean hasUsableCartIngredient(RecipeDocument source, List<CartProduct> cart,
                                              IngredientAliases aliases) {
        if (source.ingredientEvidence() == null) {
            return true;
        }
        var matches = source.ingredientEvidence().stream().filter(e -> source.hasIndexedQuote(e.quote()))
            .filter(e -> cart.stream().anyMatch(p -> aliases.matches(e.key(), p.normalizedIngredientName()))).toList();
        return matches.isEmpty() || matches.stream().anyMatch(e -> cart.stream()
            .anyMatch(p -> aliases.matches(e.key(), p.normalizedIngredientName())
                && p.confirmedFor(e.key(), aliases) && source.usableCartProduct(e.quote(), p.rawName(), aliases)));
    }

    /**
     * 선택한 원문에서 조리법과 근거 단계를 읽어 응답을 만든다.
     *
     * @param canConfirmAbsence 모든 장바구니 상품을 조회했는지 여부
     */
    private RecipeRecommendResponse result(RecipeDocument source, RecipeChoice choice, RecipeInterpretation intent,
                                           boolean canConfirmAbsence, List<String> messages,
                                           IngredientAliases aliases) {
        // 조회되지 않은 상품이 있으면 부족하다고 판정한 재료를 미확인으로 바꾸고 구매 검색어를 비운다.
        var ingredients = choice.ingredients().stream().map(item ->
            !canConfirmAbsence && item.state() == IngredientState.NOT_FOUND_IN_CART
                ? new Ingredient(item.sourceText(), "", IngredientState.UNCERTAIN, "") : item).toList();
        return response(source, intent, ingredients, choice.stepNumbers(), choice.answer(),
            purchaseCards(ingredients, messages, source, aliases));
    }

    private static RecipeRecommendResponse response(RecipeDocument source, RecipeInterpretation intent,
            List<Ingredient> ingredients, List<Integer> stepNumbers, String answer,
            List<IngredientRecommendResponse> cards) {
        // 장바구니 상품 ID를 재료명에 연결해 보유 재료 목록과 원문 재료별 상태를 만든다.
        var terms = intent.items().stream().collect(Collectors.toMap(Item::productId,
            Item::term));
        var owned = ingredients.stream().filter(i -> i.state() == IngredientState.IN_CART)
            .map(i -> terms.get(i.cartId())).distinct().toList();
        var matches = ingredients.stream().map(i -> new IngredientMatch(i.sourceText(), i.cartId(),
            i.state().name(), i.searchTerm())).toList();
        // 선택한 근거 단계와 전체 조리법을 원문에서 가져온다. 근거 번호는 1부터 센다.
        var steps = stepNumbers.stream().map(n -> new EvidenceStep(n, source.steps().get(n - 1))).toList();
        String instructions = IntStream.range(0, source.steps().size())
            .mapToObj(i -> (i + 1) + ". " + source.steps().get(i)).collect(Collectors.joining("\n"));
        // 세 제공처의 공통 필드에는 주재료 표시가 없어 기존 핵심 목록을 임의로 채우지 않는다.
        return new RecipeRecommendResponse(RecipeRecommendReason.OK, source.title(), owned, List.of(),
            cards, instructions,
            RecipeRecommendResponse.Source.from(source),
            source.ingredientsText(), matches, steps, answer);
    }

    /** 부족 재료별로 검색하고 판매명 근거가 확인된 상품만 검색 순서대로 묶는다. 후보가 없거나 조회가 실패하면 빈 목록을 반환한다. */
    private List<IngredientRecommendResponse> purchaseCards(List<Ingredient> ingredients,
            List<String> purchaseConditions, RecipeDocument source, IngredientAliases aliases) {
        // 1. 장바구니에 없다고 확인했고 구매 검색어가 있는 재료만 고른다.
        var missing = ingredients.stream().filter(i -> i.state() == IngredientState.NOT_FOUND_IN_CART
            && !i.searchTerm().isBlank() && source.hasIndexedQuote(i.sourceText())).toList();
        if (missing.isEmpty()) {
            return List.of();
        }
        try {
            // 2. 재료별 상품 후보를 한 번에 조회하고, 판매 가능한 식품을 원래 검색 순번으로 묶는다.
            var terms = missing.stream().map(i -> source.ingredientKey(i.sourceText()).orElseThrow()).toList();
            var hits = aliases.version() == 0 ? products.searchPurchaseCandidates(terms, PRODUCTS_PER_INGREDIENT)
                : products.searchPurchaseCandidates(terms, PRODUCTS_PER_INGREDIENT, aliases);
            hits = new ArrayList<>(hits);
            for (int i = 0; i < hits.size(); i++) {
                String quote = missing.get(i).sourceText();
                String term = terms.get(i);
                if (hits.get(i).size() == PRODUCTS_PER_INGREDIENT
                    && hits.get(i).stream()
                        .anyMatch(p -> !modelProduct(p).confirmedFor(term, aliases)
                            || !source.suitableProduct(quote, p.getProductName(), aliases))) {
                    hits.set(i, products.searchSuitableCandidates(aliases.names(terms.get(i)), PRODUCTS_PER_INGREDIENT,
                        p -> modelProduct(p).confirmedFor(term, aliases)
                            && source.suitableProduct(quote, p.getProductName(), aliases)));
                }
            }
            var groups = new ArrayList<PurchaseGroup>();
            var eligible = new ArrayList<List<ProductDocument>>();
            for (int i = 0; i < hits.size(); i++) {
                String term = terms.get(i);
                String quote = missing.get(i).sourceText();
                var candidates = hits.get(i).stream().filter(ProductDocument::isPurchasable)
                    .filter(d -> modelProduct(d).confirmedFor(term, aliases)
                        && aliases.matches(term, d.getNormalizedIngredientName())
                        && source.suitableProduct(quote, d.getProductName(), aliases)).toList();
                eligible.add(candidates);
                if (candidates.isEmpty() || purchaseConditions.isEmpty()) {
                    continue;
                }
                // 검색 결과에서 빈 그룹을 건너뛰어도 원래 재료를 찾을 수 있게 검색 순번으로 ID를 만든다.
                String id = "m" + (i + 1);
                var ingredient = missing.get(i);
                groups.add(new PurchaseGroup(id, ingredient.searchTerm(),
                    candidates.stream().map(RecipeRecommendService::modelProduct).toList()));
            }
            // 3. 조리 단계와 사용자가 요청한 구매 형태에 맞는지 후보별로 확인한다.
            Map<String, List<PurchaseMatch>> matches = groups.isEmpty() ? Map.of()
                : recipeAiService.confirmPurchases(groups, purchaseConditions, source.steps());
            // 4. 확인된 상품 ID를 원래 검색 순서에 맞춰 담고, 후보가 남은 재료만 카드로 내보낸다.
            var cards = new ArrayList<IngredientRecommendResponse>();
            for (int i = 0; i < hits.size(); i++) {
                var selectedIds = matches.getOrDefault("m" + (i + 1), List.of()).stream()
                    .map(PurchaseMatch::productId).collect(Collectors.toSet());
                var selected = eligible.get(i).stream()
                    .filter(doc -> purchaseConditions.isEmpty() || selectedIds.contains(doc.getProductId().toString()))
                    .map(ProductSummaryResponse::from).toList();
                if (log.isDebugEnabled()) {
                    log.debug("recipe.purchase group=m{} candidates={} shown={} ingredient={}", i + 1,
                        hits.get(i).stream().map(ProductDocument::getProductId).toList(),
                        selected.stream().map(ProductSummaryResponse::productId).toList(), missing.get(i).sourceText());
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
        var entry = doc.getIngredientNormalization();
        var proof = entry == null ? null : new IngredientAliases.ProductProof(entry.key(), doc.getProductName(),
            doc.getProductCategoryName(), entry.evidence(), entry.form());
        return new CartProduct(doc.getProductId().toString(), doc.getProductName(), doc.getProductCategoryName(),
            doc.getNormalizedIngredientName(), proof);
    }
}
