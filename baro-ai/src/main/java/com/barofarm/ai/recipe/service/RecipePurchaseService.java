package com.barofarm.ai.recipe.service;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.IngredientRecommendResponse;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSummaryResponse;
import com.barofarm.ai.search.service.ProductSearchService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 판매 가능한 장바구니 상품을 조회하고 레시피에 부족한 재료별로 구매 상품을 찾는다. */
final class RecipePurchaseService {
    // 추천 서비스의 로그 설정 하나로 검색한 상품과 실제 표시한 상품을 비교할 수 있게 한다.
    private static final Logger LOG = LoggerFactory.getLogger(RecipeRecommendService.class);
    private static final int PRODUCTS_PER_INGREDIENT = 2;

    private final ProductSearchService products;

    RecipePurchaseService(ProductSearchService products) {
        this.products = products;
    }

    /** 검색 응답 순서가 달라도 장바구니 순서로 판매 가능한 상품을 돌려준다. */
    List<CartProduct> findPurchasableCartProducts(List<UUID> productIds) {
        Map<UUID, ProductDocument> documentsById = new HashMap<>();
        for (ProductDocument document : products.findByIds(productIds)) {
            documentsById.put(document.getProductId(), document);
        }

        List<CartProduct> cartProducts = new ArrayList<>();
        for (UUID productId : productIds) {
            ProductDocument document = documentsById.get(productId);
            if (document == null || !document.isPurchasable()) {
                continue;
            }
            cartProducts.add(toCartProduct(document));
        }
        return List.copyOf(cartProducts);
    }

    /** 상품 조회가 중간에 실패하면 구매 후보는 모두 비우고 레시피는 그대로 보여 준다. */
    List<IngredientRecommendResponse> purchaseCards(List<Ingredient> ingredients,
            RecipeDocument source, IngredientAliases aliases) {
        List<PurchaseTarget> targets = findPurchaseTargets(ingredients, source);
        if (targets.isEmpty()) {
            return List.of();
        }

        try {
            List<IngredientCandidates> candidatesByIngredient = findProductsByIngredient(targets, source, aliases);
            return buildPurchaseCards(candidatesByIngredient, source, aliases);
        } catch (RuntimeException failure) {
            LOG.warn("부족 재료 상품 조회 실패", failure);
            return List.of();
        }
    }

    /** 화면에는 '다진 마늘 1큰술'을 표시하고 상품은 '마늘'로 검색한다. */
    private record PurchaseTarget(String quote, String key) { }

    private static List<PurchaseTarget> findPurchaseTargets(List<Ingredient> ingredients, RecipeDocument source) {
        List<PurchaseTarget> targets = new ArrayList<>();
        for (Ingredient ingredient : ingredients) {
            if (ingredient.state() != IngredientState.NOT_FOUND_IN_CART || ingredient.searchTerm().isBlank()) {
                continue;
            }

            // '대파와 양파' 한 구절에 두 재료가 연결돼 있다면 어느 상품을 보여 줘야 할지 정할 수 없어 건너뛴다.
            String quote = ingredient.sourceText();
            Optional<String> key = source.ingredientKey(quote);
            if (key.isPresent()) {
                targets.add(new PurchaseTarget(quote, key.get()));
            }
        }
        return targets;
    }

    private record IngredientCandidates(PurchaseTarget ingredient, List<ProductDocument> products) { }

    private List<IngredientCandidates> findProductsByIngredient(List<PurchaseTarget> targets,
            RecipeDocument source, IngredientAliases aliases) {
        List<List<ProductDocument>> firstResults = searchAllIngredients(targets, aliases);
        List<IngredientCandidates> groups = new ArrayList<>();
        // 마늘 후보가 없어도 그 자리를 지우면 다음 재료인 새우젓 상품이 마늘에 연결된다.
        for (int index = 0; index < firstResults.size(); index++) {
            PurchaseTarget ingredient = targets.get(index);
            List<ProductDocument> candidates = supplementIfNeeded(ingredient, firstResults.get(index), source, aliases);
            groups.add(new IngredientCandidates(ingredient, candidates));
        }
        return groups;
    }

    /** 부족한 재료가 여러 개여도 첫 조회는 검색 서버에 한 번만 요청한다. */
    private List<List<ProductDocument>> searchAllIngredients(List<PurchaseTarget> targets, IngredientAliases aliases) {
        List<String> keys = targets.stream().map(PurchaseTarget::key).toList();
        if (aliases.version() == 0) {
            return products.searchPurchaseCandidates(keys, PRODUCTS_PER_INGREDIENT);
        }
        return products.searchPurchaseCandidates(keys, PRODUCTS_PER_INGREDIENT, aliases);
    }

    /** 처음 두 상품을 모두 받았는데 하나라도 재료나 조리 용도가 맞지 않을 때만 다시 찾는다. */
    private List<ProductDocument> supplementIfNeeded(PurchaseTarget ingredient, List<ProductDocument> initialProducts,
            RecipeDocument source, IngredientAliases aliases) {
        if (initialProducts.size() != PRODUCTS_PER_INGREDIENT) {
            return initialProducts;
        }

        Predicate<ProductDocument> suitable = product -> fitsRecipe(product, ingredient, source, aliases);
        if (initialProducts.stream().allMatch(suitable)) {
            return initialProducts;
        }

        // 상품 ID 순으로 처음부터 다시 찾으므로 두 목록을 합치면 같은 상품이 중복될 수 있다.
        List<String> names = aliases.names(ingredient.key());
        return products.searchSuitableCandidates(names, PRODUCTS_PER_INGREDIENT, suitable);
    }

    /** 연어라는 재료명이 맞아도 횟감이 필요한 요리에 구이용 연어를 권하면 안 된다. */
    private static boolean fitsRecipe(ProductDocument product, PurchaseTarget ingredient, RecipeDocument source,
            IngredientAliases aliases) {
        if (!toCartProduct(product).confirmedFor(ingredient.key(), aliases)) {
            return false;
        }
        return source.suitableProduct(ingredient.quote(), product.getProductName(), aliases);
    }

    /** 구매할 상품이 있는 재료만 골라 재료를 확인한 순서대로 표시한다. */
    private static List<IngredientRecommendResponse> buildPurchaseCards(
            List<IngredientCandidates> candidatesByIngredient, RecipeDocument source, IngredientAliases aliases) {
        List<IngredientRecommendResponse> cards = new ArrayList<>();
        Set<UUID> displayedProductIds = new HashSet<>();
        int groupNumber = 0;
        for (IngredientCandidates group : candidatesByIngredient) {
            groupNumber++;
            PurchaseTarget ingredient = group.ingredient();
            List<ProductSummaryResponse> selected = selectCardProducts(group, displayedProductIds, source, aliases);

            if (LOG.isDebugEnabled()) {
                LOG.debug("recipe.purchase group=m{} candidates={} shown={} ingredient={}", groupNumber,
                    group.products().stream().map(ProductDocument::getProductId).toList(),
                    selected.stream().map(ProductSummaryResponse::productId).toList(), ingredient.quote());
            }
            if (!selected.isEmpty()) {
                cards.add(new IngredientRecommendResponse(ingredient.quote(), List.copyOf(selected)));
            }
        }
        return cards;
    }

    /** 한 상품이 여러 재료와 일치해도 처음 선택한 재료에만 표시한다. */
    private static List<ProductSummaryResponse> selectCardProducts(IngredientCandidates group,
            Set<UUID> displayedProductIds, RecipeDocument source, IngredientAliases aliases) {
        List<ProductSummaryResponse> selected = new ArrayList<>();
        for (ProductDocument product : group.products()) {
            if (!canRecommendProduct(product, group.ingredient(), source, aliases)) {
                continue;
            }
            if (!displayedProductIds.add(product.getProductId())) {
                continue;
            }
            selected.add(ProductSummaryResponse.from(product));
            if (selected.size() == PRODUCTS_PER_INGREDIENT) {
                break;
            }
        }
        return selected;
    }

    private static boolean canRecommendProduct(ProductDocument product, PurchaseTarget target,
                                               RecipeDocument source, IngredientAliases aliases) {
        if (!product.isPurchasable()) {
            return false;
        }
        if (!toCartProduct(product).confirmedFor(target.key(), aliases)) {
            return false;
        }
        // '새우젓으로 맛낸 김치'처럼 판매명에 재료가 들어 있어도 색인된 재료명이 다르면 제외한다.
        if (!aliases.matches(target.key(), product.getNormalizedIngredientName())) {
            return false;
        }
        return source.suitableProduct(target.quote(), product.getProductName(), aliases);
    }

    /** 모델에는 상품 ID, 판매명, 분류를 전달하고 서버는 저장된 재료명과 판정 근거까지 확인한다. */
    private static CartProduct toCartProduct(ProductDocument doc) {
        var entry = doc.getIngredientNormalization();
        // 상품에 재료명을 정한 기록이 없으면 판매명만 보고 그 근거를 새로 만들지 않는다.
        IngredientAliases.ProductProof proof = null;
        if (entry != null) {
            proof = new IngredientAliases.ProductProof(entry.key(), doc.getProductName(), doc.getProductCategoryName(),
                entry.evidence(), entry.form());
        }
        return new CartProduct(doc.getProductId().toString(), doc.getProductName(), doc.getProductCategoryName(),
            doc.getNormalizedIngredientName(), proof);
    }
}
