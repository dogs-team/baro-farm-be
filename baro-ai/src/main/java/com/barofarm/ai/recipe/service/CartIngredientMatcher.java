package com.barofarm.ai.recipe.service;

import static com.barofarm.ai.recipe.service.RecipeConditionText.mentions;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Item;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.ItemState;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** 레시피에 필요한 재료를 장바구니 상품과 사용자가 집에 있다고 한 재료에 대조한다. */
public final class CartIngredientMatcher {
    private final RecipeDocument source;
    private final RecipeInterpretation intent;
    private final List<CartProduct> cart;
    private final List<String> messages;
    private final boolean fullyClassifiedCart;
    private final IngredientAliases aliases;

    CartIngredientMatcher(RecipeDocument source, RecipeInterpretation intent, List<CartProduct> cart,
            List<String> messages, boolean fullyClassifiedCart, IngredientAliases aliases) {
        this.source = source;
        this.intent = intent;
        this.cart = cart;
        this.messages = messages;
        this.fullyClassifiedCart = fullyClassifiedCart;
        this.aliases = aliases;
    }

    /**
     * 재료를 갖고 있는지, 있다면 어떤 상품인지 장바구니와 사용자 요청에서 다시 확인한다.
     *
     * @param key '감자 1개'에 연결된 '감자'처럼 검색에 쓰는 이름. 하나로 좁힐 수 없으면 비어 있다.
     * @return 장바구니에 없는 상품을 담았다고 표시하는 등 정보가 모순되면 빈 결과를 반환한다.
     *         쓸 수 있는 상품을 하나로 정할 수 없는 경우에는 재료를 남기고 UNCERTAIN으로 표시한다.
     */
    Optional<Ingredient> verify(Ingredient item, Optional<String> key) {
        List<Item> matches = matchingCartItems(key);
        boolean atHome = key.isPresent() && hasAtHome(key.get());
        if (item.state() == IngredientState.IN_CART) {
            return verifyCartProduct(item, key.orElse(""), matches);
        }
        // 장바구니에서 확인한 재료에만 상품 ID가 있어야 한다.
        if (!item.cartId().isEmpty()) {
            return Optional.empty();
        }

        String quote = item.sourceText();
        // 사전을 적용하면 '집에 계란이 있어'라는 말로 원문의 '달걀'도 집 재료로 확정할 수 있다.
        if (atHome && (aliases.version() > 0 || item.state() == IngredientState.AT_HOME)) {
            return Optional.of(new Ingredient(quote, "", IngredientState.AT_HOME, ""));
        }
        if (item.state() == IngredientState.AT_HOME) {
            return Optional.empty();
        }
        if (item.state() == IngredientState.NOT_FOUND_IN_CART) {
            // 장바구니의 '계란'을 놓치고 '달걀'을 사라고 하지 않도록 동의어로 찾은 상품도 확인한다.
            if (aliases.version() > 0 && !matches.isEmpty()) {
                return Optional.of(resolveUnknown(quote));
            }
            if (atHome || !matches.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new Ingredient(quote, "", IngredientState.NOT_FOUND_IN_CART, key.orElse("")));
        }
        return Optional.of(resolveUnknown(quote));
    }

    /** 재료명에 맞는 상품 ID인지 검증하고, 그 상품을 이 요리에 쓸 수 있는지 판단한다. */
    private Optional<Ingredient> verifyCartProduct(Ingredient item, String key, List<Item> matches) {
        if (!containsProductId(matches, item.cartId())) {
            return Optional.empty();
        }
        int usableCount = 0;
        boolean selectedProductUsable = false;
        for (CartProduct product : cart) {
            if (!containsProductId(matches, product.productId())) {
                continue;
            }
            if (!canUse(product, source, item.sourceText(), key, aliases)) {
                continue;
            }
            usableCount++;
            if (product.productId().equals(item.cartId())) {
                selectedProductUsable = true;
            }
        }
        // 사전으로 계란과 달걀이 연결돼 둘 다 쓸 수 있으면 어느 상품을 쓸지 하나로 확정하지 않는다.
        boolean ambiguous = aliases.version() > 0 && usableCount > 1;
        if (!selectedProductUsable || ambiguous) {
            return Optional.of(uncertain(item.sourceText()));
        }
        return Optional.of(new Ingredient(item.sourceText(), item.cartId(), IngredientState.IN_CART, ""));
    }

    private static boolean containsProductId(List<Item> matches, String productId) {
        return matches.stream().anyMatch(item -> item.productId().equals(productId));
    }

    private List<Item> matchingCartItems(Optional<String> key) {
        List<Item> matches = new ArrayList<>();
        for (Item item : intent.items()) {
            if (item.state() != ItemState.KNOWN || isExcluded(item.term())) {
                continue;
            }
            if (key.isPresent() && aliases.matches(key.get(), item.term())) {
                matches.add(item);
            }
        }
        return matches;
    }

    private boolean isExcluded(String name) {
        return intent.excludedIngredients().stream().anyMatch(term -> aliases.matches(term, name));
    }

    private boolean hasAtHome(String key) {
        return intent.homeIngredients().stream().anyMatch(term -> aliases.matches(key, term));
    }

    /**
     * 재료표에 있는 재료를 집이나 장바구니에서 찾을 수 있는지 판정한다.
     * 장바구니에 내용물을 모르는 상품이 하나라도 있으면 부족한 재료를 단정하지 않는다.
     */
    Ingredient resolveUnknown(String quote) {
        if (!fullyClassifiedCart) {
            return uncertain(quote);
        }
        Optional<String> key = source.ingredientKey(quote);
        if (key.isPresent() && hasAtHome(key.get())) {
            return new Ingredient(quote, "", IngredientState.AT_HOME, "");
        }
        return resolve(uncertain(quote), source, cart, this::mentionedByUser, aliases);
    }

    private static Ingredient uncertain(String quote) {
        return new Ingredient(quote, "", IngredientState.UNCERTAIN, "");
    }

    /** '김은 조미된 것만'처럼 사용자가 직접 언급한 재료는 이름만 보고 구매할 재료로 확정하지 않는다. */
    private boolean mentionedByUser(RecipeDocument.Evidence entry) {
        for (String term : intent.homeIngredients()) {
            if (aliases.matches(term, entry.key())) {
                return true;
            }
        }
        for (String message : messages) {
            for (String name : aliases.names(entry.key())) {
                if (mentions(message, name)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 재료표에서 인용한 문구가 검색용 재료명 하나에 한 번만 연결됐을 때 장바구니와 대조한다.
     *
     * @param userCondition 사용자가 직접 언급한 재료처럼 자동으로 구매를 권하면 안 되는 항목을 가린다.
     * @return 같은 재료가 없으면 부족, 사용 가능한 상품이 하나면 보유, 그 외에는 입력 상태를 유지한다.
     */
    public static Ingredient resolve(Ingredient item, RecipeDocument source, List<CartProduct> cart,
                                     Predicate<RecipeDocument.Evidence> userCondition,
                                     IngredientAliases aliases) {
        String quote = item.sourceText();
        if (!source.hasIndexedQuote(quote)) {
            return item;
        }
        List<RecipeDocument.Evidence> entries = source.ingredientEvidence().stream()
            .filter(entry -> quote.equals(entry.quote())).toList();
        // 같은 '감자 1개'가 두 번 기록돼도 한 항목으로 합치지 않고 판정을 보류한다.
        if (entries.size() != 1) {
            return item;
        }
        RecipeDocument.Evidence entry = entries.getFirst();
        String key = entry.key();
        if (key == null || key.isBlank() || userCondition.test(entry)) {
            return item;
        }

        List<CartProduct> matches = cart.stream()
            .filter(product -> aliases.matches(key, product.normalizedIngredientName())).toList();
        if (matches.isEmpty()) {
            return new Ingredient(quote, "", IngredientState.NOT_FOUND_IN_CART, key);
        }

        // 구이용 연어만 담은 경우에도 연어 자체는 있다. 횟감으로 쓸 수 없다고 곧바로 재구매를 권하지 않는다.
        List<CartProduct> usable = new ArrayList<>();
        for (CartProduct product : matches) {
            if (canUse(product, source, quote, key, aliases)) {
                usable.add(product);
            }
        }
        if (usable.size() != 1) {
            return item;
        }
        return new Ingredient(quote, usable.getFirst().productId(), IngredientState.IN_CART, "");
    }

    /** 재료명이 일치해도 구이용 연어를 횟감으로 쓸 수 없는 경우처럼 요리에 맞지 않는 상품이 있는지 확인한다. */
    boolean hasUnusableProduct() {
        if (source.ingredientEvidence() == null) {
            return false;
        }
        for (RecipeDocument.Evidence entry : source.ingredientEvidence()) {
            for (CartProduct product : cart) {
                if (!aliases.matches(entry.key(), product.normalizedIngredientName())) {
                    continue;
                }
                if (!canUse(product, source, entry.quote(), entry.key(), aliases)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean canUse(CartProduct product, RecipeDocument source, String quote, String key,
            IngredientAliases aliases) {
        return product.confirmedFor(key, aliases) && source.usableCartProduct(quote, product.rawName(), aliases);
    }
}
