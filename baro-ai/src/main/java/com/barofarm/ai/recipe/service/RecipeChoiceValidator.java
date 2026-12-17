package com.barofarm.ai.recipe.service;

import static com.barofarm.ai.recipe.service.RecipeConditionText.blank;
import static com.barofarm.ai.recipe.service.RecipeConditionText.mentions;
import static com.barofarm.ai.recipe.service.RecipeConditionText.text;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.schema.RecipeChoice;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeChoice.Status;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.SourceSelection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 모델이 고른 레시피와 인용한 조리 단계가 실제 검색 결과에 있는지 확인한다. */
public final class RecipeChoiceValidator {

    private static final Logger LOG = LoggerFactory.getLogger(RecipeAiService.class);

    /** 조건을 만족하는 요리가 없다는 뜻이다. 모델 응답이 잘못된 경우에는 빈 Optional을 반환한다. */
    static final RecipeChoice NO_MATCH = new RecipeChoice(Status.NO_MATCH, "", List.of(), "", List.of());

    /**
     * 재료표에서 장바구니 상품 하나와만 일치하는 재료와, 따로 사야 할 필수 재료를 먼저 담는다.
     * 나머지 재료는 검증할 때 뒤에 덧붙인다. 이 순서대로 구매할 상품도 표시한다.
     *
     * @param fullyClassifiedCart 모든 상품을 조회하고 재료명까지 식별했을 때만 true
     */
    static Optional<RecipeChoice> fromSource(SourceSelection selection, RecipeInterpretation intent,
            List<RecipeDocument> candidates, List<String> messages, List<CartProduct> cart,
            boolean fullyClassifiedCart, IngredientAliases aliases) {
        List<Ingredient> initialMatches = List.of();
        Optional<RecipeDocument> source = candidates.stream()
            .filter(candidate -> candidate.recipeId().equals(selection.recipeId())).findFirst();
        if (selection.status() == Status.MATCH && source.isPresent()) {
            RecipeDocument recipe = source.get();
            if (recipe.ingredientEvidence() == null) {
                return rejectChoice("INGREDIENT_QUOTE");
            }
            initialMatches = initialIngredients(recipe, intent, cart, fullyClassifiedCart, aliases);
        }
        RecipeChoice raw = new RecipeChoice(selection.status(), selection.recipeId(), selection.stepNumbers(),
            selection.answer(), initialMatches);
        return validate(raw, intent, candidates, messages, cart, fullyClassifiedCart, aliases);
    }

    /** 원문 순서대로 먼저 연결할 수 있는 재료만 담는다. 상품을 하나로 좁힐 수 없는 경우는 뒤에서 다시 판정한다. */
    private static List<Ingredient> initialIngredients(RecipeDocument source, RecipeInterpretation intent,
            List<CartProduct> cart, boolean fullyClassifiedCart, IngredientAliases aliases) {
        List<Ingredient> initialMatches = new ArrayList<>();
        Set<String> seenIngredientNames = new HashSet<>();
        for (RecipeDocument.Evidence entry : source.ingredientEvidence()) {
            String key = entry.key();
            String quote = entry.quote();
            if (blank(key) || !source.hasIndexedQuote(quote)) {
                continue;
            }
            // '감자 1개'와 '감자 2개'가 모두 있으면 먼저 나온 구절을 쓴다.
            if (!seenIngredientNames.add(nameBeforeAmount(quote))) {
                continue;
            }
            List<CartProduct> matches = cart.stream()
                .filter(product -> aliases.matches(key, product.normalizedIngredientName())).toList();
            if (matches.size() == 1) {
                initialMatches.add(new Ingredient(quote, matches.getFirst().productId(), IngredientState.IN_CART, ""));
            } else if (fullyClassifiedCart && matches.isEmpty() && needsRequiredIngredient(key, intent, aliases)) {
                initialMatches.add(new Ingredient(quote, "", IngredientState.NOT_FOUND_IN_CART, key));
            }
        }
        return initialMatches;
    }

    /** '꼭 넣어 줘'라고 한 재료도 집에 있거나 제외 요청과 겹치면 부족 목록에 넣지 않는다. */
    private static boolean needsRequiredIngredient(String key, RecipeInterpretation intent, IngredientAliases aliases) {
        boolean required = intent.requiredIngredients().stream().anyMatch(term -> aliases.matches(key, term));
        if (!required || intent.homeIngredients().stream().anyMatch(term -> aliases.matches(key, term))) {
            return false;
        }
        return intent.excludedIngredients().stream().noneMatch(term -> aliases.matches(key, term));
    }

    private RecipeChoiceValidator() {
    }

    /**
     * 모델이 고른 레시피 ID와 조리 단계 번호를 원문과 대조한 뒤 재료별 보유 상태를 확정한다.
     *
     * @param raw 모델의 선택 결과에 서버가 먼저 연결한 재료를 더한 값
     * @param candidates 모델에 보여 준 원문 목록. 이 안에 있는 ID만 선택할 수 있다.
     * @param fullyClassifiedCart 모든 장바구니 상품을 조회하고 재료명까지 식별했는지 여부
     *
     * @return 검증된 선택, 요청 조건과 충돌하면 NO_MATCH, 원문 참조나 응답 형식이 잘못되면 빈 Optional
     */
    static Optional<RecipeChoice> validate(RecipeChoice raw, RecipeInterpretation intent,
                                           List<RecipeDocument> candidates, List<String> messages,
                                           List<CartProduct> cart, boolean fullyClassifiedCart,
                                           IngredientAliases aliases) {
        if (raw == null || raw.status() == null) {
            return rejectChoice("STATUS");
        }
        if (raw.status() == Status.NO_MATCH) {
            // 요리를 고르지 않았다면 원문 ID, 답변, 단계 번호와 재료가 모두 비어 있어야 한다.
            if (!NO_MATCH.equals(raw)) {
                return rejectChoice("NO_MATCH_FIELDS");
            }
            return Optional.of(NO_MATCH);
        }

        RecipeDocument source = candidates.stream()
            .filter(candidate -> candidate.recipeId().equals(raw.recipeId()))
            .findFirst()
            .orElse(null);
        if (source == null) {
            return rejectChoice("SOURCE_ID");
        }
        if (blank(raw.answer()) || raw.ingredients() == null) {
            return rejectChoice("MISSING_ANSWER_OR_INGREDIENTS");
        }
        if (!validStepNumbers(raw.stepNumbers(), source)) {
            return rejectChoice("STEP_NUMBERS");
        }
        if (mentionsUnselectedCandidateTitle(raw.answer(), source, candidates)) {
            return rejectChoice("OTHER_TITLE");
        }

        // 원문은 유효해도 사용자 조건에 맞지 않으면 추천할 수 없다.
        if (conflictsWithConditions(source, intent, aliases)) {
            return Optional.of(NO_MATCH);
        }
        CartIngredientMatcher matcher = new CartIngredientMatcher(source, intent, cart, messages,
            fullyClassifiedCart, aliases);
        return verifyIngredients(raw, source, matcher, aliases);
    }

    /** 먼저 판정한 재료가 재료표에 실제로 있는지 확인하고 남은 재료를 원문 순서대로 덧붙인다. */
    private static Optional<RecipeChoice> verifyIngredients(RecipeChoice raw, RecipeDocument source,
            CartIngredientMatcher matcher, IngredientAliases aliases) {
        Set<String> seenIngredientNames = new HashSet<>();
        List<Ingredient> verifiedIngredients = new ArrayList<>();
        for (Ingredient item : raw.ingredients()) {
            if (!hasIngredientFields(item)) {
                return rejectChoice("INGREDIENT_QUOTE");
            }
            String quote = item.sourceText();
            String name = nameBeforeAmount(quote);
            if (name.isBlank()) {
                return rejectChoice("INGREDIENT_QUOTE");
            }
            Optional<String> key = source.ingredientKey(quote);
            if (key.isEmpty() && !singleQuoteIn(source.ingredientsText(), quote)) {
                return rejectChoice("INGREDIENT_QUOTE");
            }
            if (!seenIngredientNames.add(name)) {
                return rejectChoice("INGREDIENT_QUOTE");
            }
            Optional<Ingredient> verified = matcher.verify(item, key);
            if (verified.isEmpty()) {
                if (item.state() == IngredientState.IN_CART) {
                    return rejectChoice("CART_ANCHOR");
                }
                return rejectChoice("INGREDIENT_STATE");
            }
            verifiedIngredients.add(verified.get());
        }

        // 사전이 없으면 이미 확인한 재료 중 하나는 장바구니 상품과 일치해야 한다.
        // 사전이 있으면 남은 재료에서 다른 이름으로 담긴 상품을 찾을 수 있다.
        if (aliases.version() == 0 && !hasCartIngredient(verifiedIngredients)) {
            return rejectChoice("NO_CART_ANCHOR");
        }
        for (RecipeDocument.Evidence entry : source.ingredientEvidence()) {
            String quote = entry.quote();
            if (source.hasIndexedQuote(quote) && seenIngredientNames.add(nameBeforeAmount(quote))) {
                verifiedIngredients.add(matcher.resolveUnknown(quote));
            }
        }
        if (!hasCartIngredient(verifiedIngredients)) {
            // 구이용 연어만 담았는데 회를 고른 경우에는 추천할 요리가 없는 것으로 처리한다.
            if (matcher.hasUnusableProduct()) {
                return Optional.of(NO_MATCH);
            }
            return rejectChoice("NO_CART_ANCHOR");
        }
        return Optional.of(new RecipeChoice(Status.MATCH, source.recipeId(), List.copyOf(raw.stepNumbers()),
            raw.answer(), List.copyOf(verifiedIngredients)));
    }

    private static boolean hasIngredientFields(Ingredient item) {
        return item != null && item.state() != null && !blank(item.sourceText())
            && item.cartId() != null && item.searchTerm() != null;
    }

    private static boolean hasCartIngredient(List<Ingredient> ingredients) {
        return ingredients.stream().anyMatch(item -> item.state() == IngredientState.IN_CART);
    }

    /** 추천 이유를 뒷받침하는 조리 단계가 하나 이상 필요하다. 번호는 순서가 달라도 되지만 중복될 수 없다. */
    private static boolean validStepNumbers(List<Integer> numbers, RecipeDocument source) {
        if (numbers == null || numbers.isEmpty()) {
            return false;
        }
        Set<Integer> seen = new HashSet<>();
        for (Integer number : numbers) {
            if (number == null || number < 1 || number > source.steps().size()) {
                return false;
            }
            if (!seen.add(number)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 검색 후보를 좁힐 때와 모델이 고른 원문을 검증할 때 같은 기준을 적용한다.
     * 제외 재료는 조리 단계에서만 발견해도 거른다. 필수 재료는 재료표에 있어야 한다.
     */
    public static boolean conflictsWithConditions(RecipeDocument source, RecipeInterpretation intent,
                                                  IngredientAliases aliases) {
        String whole = source.ingredientsText() + "\n" + String.join("\n", source.steps());
        for (String excluded : intent.excludedIngredients()) {
            if (aliases.names(excluded).stream().anyMatch(source::usesIngredient)) {
                return true;
            }
        }
        for (String tool : intent.excludedTools()) {
            if (usesTool(whole, tool)) {
                return true;
            }
        }
        for (String required : intent.requiredIngredients()) {
            if (aliases.names(required).stream().noneMatch(source::hasIngredient)) {
                return true;
            }
        }
        return false;
    }

    private static Optional<RecipeChoice> rejectChoice(String reason) {
        LOG.debug("recipe.choice rejected={}", reason);
        return Optional.empty();
    }

    /** 답변에서 다른 후보의 제목을 찾되, 선택한 원문에도 있는 표현은 허용한다. */
    private static boolean mentionsUnselectedCandidateTitle(String answer, RecipeDocument selected,
                                                    List<RecipeDocument> candidates) {
        String answerText = titleText(answer);
        List<String> original = new ArrayList<>();
        original.add(titleText(selected.title()));
        original.add(titleText(selected.ingredientsText()));
        // '감자1개'처럼 분량이 붙어 있어도 '감자'가 원문에 나온 표현임을 확인한다.
        String spaced = selected.ingredientsText().replaceAll("(?<=\\p{L})(?=\\d)", " ");
        original.add(titleText(spaced));
        for (String step : selected.steps()) {
            original.add(titleText(step));
        }
        for (RecipeDocument candidate : candidates) {
            String name = titleText(candidate.title());
            if (selected.recipeId().equals(candidate.recipeId()) || name.isEmpty()) {
                continue;
            }
            // 후보가 '감자전'이면 '감자전보다'는 다른 요리를 언급한 것이지만 '감자전분'은 재료명이다.
            Pattern title = Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(name)
                + "(?:이라는|라는|이라고|라고|입니다|이에요|예요|이며|이고|이나|나|이랑|랑|보다|처럼|까지"
                + "|으로는|에서는|으로|에서|에는|에도|만|를|을|이|가|은|는|와|과|로|에|도|의)?(?![\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            if (!title.matcher(answerText).find()) {
                continue;
            }
            if (original.stream().noneMatch(line -> title.matcher(line).find())) {
                return true;
            }
        }
        return false;
    }

    private static String titleText(String value) {
        return text(value).strip().replaceAll("(?U)\\s+", " ");
    }

    /** 제외할 도구가 재료표나 단계에 언급됐는지 본다. 팬과 믹서는 다른 표기도 함께 찾는다. */
    private static boolean usesTool(String whole, String tool) {
        return switch (tool) {
            case "프라이팬", "후라이팬", "팬" -> Stream.of("프라이팬", "후라이팬", "팬").anyMatch(t -> mentions(whole, t));
            case "믹서", "믹서기", "블렌더" -> Stream.of("믹서", "믹서기", "블렌더").anyMatch(t -> mentions(whole, t));
            default -> mentions(whole, tool);
        };
    }

    /** '모시조개'에서 '조개'만 잘라 인용하거나 두 재료를 한꺼번에 인용하면 거절한다. */
    private static boolean singleQuoteIn(String list, String quote) {
        if (!isSingleIngredientField(quote)) {
            return false;
        }
        // 앞에 글자가 있거나 뒤에 글자·숫자가 이어지면 더 긴 단어의 일부일 수 있다.
        return Pattern.compile("(?<![\\p{L}])" + Pattern.quote(quote) + "(?![\\p{L}\\p{N}])").matcher(list).find();
    }

    /** 재료 인용에서 수량이나 ‘약간’ 같은 분량을 떼어, 같은 재료를 비교할 이름을 반환한다. */
    private static String nameBeforeAmount(String quote) {
        return quote.replaceFirst("\\s*(?:\\d|\\s+(?:약간|적당량|조금)\\s*$).*", "").strip();
    }

    /** '감자, 양파'는 두 항목이다. '물 1,000ml'나 '채소(감자, 양파)' 안의 쉼표는 항목을 나누지 않는다. */
    private static boolean isSingleIngredientField(String text) {
        int openBrackets = 0;
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            if ("([（［".indexOf(ch) >= 0) {
                openBrackets++;
                continue;
            }
            if (")]）］".indexOf(ch) >= 0) {
                if (openBrackets == 0) {
                    return false;
                }
                openBrackets--;
                continue;
            }
            boolean separator = ",，;\n".indexOf(ch) >= 0;
            if (openBrackets == 0 && separator && !isCommaBetweenDigits(text, index)) {
                return false;
            }
        }
        return openBrackets == 0;
    }

    private static boolean isCommaBetweenDigits(String text, int index) {
        return text.charAt(index) == ',' && index > 0 && index + 1 < text.length()
            && Character.isDigit(text.charAt(index - 1)) && Character.isDigit(text.charAt(index + 1));
    }
}
