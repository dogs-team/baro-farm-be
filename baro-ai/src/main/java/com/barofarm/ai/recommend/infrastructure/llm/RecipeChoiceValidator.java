package com.barofarm.ai.recommend.infrastructure.llm;

import static com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.blank;
import static com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.mentions;
import static com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.text;

import com.barofarm.ai.common.ingredient.IngredientAliases;
import com.barofarm.ai.recommend.application.LinkedIngredientOwnership;
import com.barofarm.ai.recommend.application.port.RecipeSelection.CartProduct;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Choice;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Ingredient;
import com.barofarm.ai.recommend.application.port.RecipeSelection.IngredientState;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Interpretation;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Item;
import com.barofarm.ai.recommend.application.port.RecipeSelection.ItemState;
import com.barofarm.ai.recommend.application.port.RecipeSelection.Status;
import com.barofarm.ai.recommend.domain.RecipeSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 모델이 반환한 요리와 재료별 보유 판정을 검색 원문과 대조한다. */
final class RecipeChoiceValidator {

    private static final Logger LOG = LoggerFactory.getLogger(RecipeGrounding.class);

    /** 유효한 후보가 없을 때의 구조화된 응답. 모델 오류는 Optional.empty()로 구분한다. */
    static final Choice NO_MATCH = new Choice(Status.NO_MATCH, "", List.of(), "", List.of());

    private RecipeChoiceValidator() {
    }

    /**
     * 모델이 선택한 원문과 근거를 대조한다.
     *
     * @return 검증된 선택, 요청 조건과 충돌하면 NO_MATCH, 원문 참조나 응답 형식이 잘못되면 빈 Optional
     */
    static Optional<Choice> validate(Choice raw, Interpretation intent, List<RecipeSource> candidates,
                                     List<String> messages, List<CartProduct> cart,
                                     boolean fullyClassifiedCart, IngredientAliases aliases) {
        // 1. 모델이 선택 결과를 보냈는지 확인하고, 조건에 맞는 후보가 없다는 응답은 따로 검증한다.
        if (raw == null || raw.status() == null) {
            return rejectChoice("STATUS");
        }
        if (raw.status() == Status.NO_MATCH) {
            return NO_MATCH.equals(raw) ? Optional.of(NO_MATCH) : rejectChoice("NO_MATCH_FIELDS");
        }
        // 2. 선택한 ID가 검색 후보에 있고 인용한 단계 번호가 실제 원문 범위에 있는지 확인한다.
        RecipeSource source = candidates.stream().filter(c -> c.recipeId().equals(raw.recipeId())).findFirst()
            .orElse(null);
        if (source == null) {
            return rejectChoice("SOURCE_ID");
        }
        if (blank(raw.answer()) || raw.ingredients() == null) {
            return rejectChoice("MISSING_ANSWER_OR_INGREDIENTS");
        }
        if (raw.stepNumbers() == null || raw.stepNumbers().isEmpty()
            || new HashSet<>(raw.stepNumbers()).size() != raw.stepNumbers().size()
            || raw.stepNumbers().stream().anyMatch(n -> n == null || n < 1 || n > source.steps().size())) {
            return rejectChoice("STEP_NUMBERS");
        }
        if (mentionsUnselectedCandidateTitle(raw.answer(), source, candidates)) {
            return rejectChoice("OTHER_TITLE");
        }
        // 3. 원문에서 제외 재료·도구 또는 필수 재료 조건과 충돌하는 내용이 있으면 NO_MATCH로 돌려준다.
        if (conflictsWithConditions(source, intent, aliases)) {
            return Optional.of(NO_MATCH);
        }
        // 4. 재료마다 원문 인용을 확인하고, 보유 판정은 해당 장바구니 상품 또는 집 재료와 대조한다.
        Set<String> seen = new HashSet<>();
        List<Ingredient> result = new ArrayList<>();
        var resolveUnknown = unknownResolver(fullyClassifiedCart, source, cart, intent, messages, aliases);
        for (Ingredient item : raw.ingredients()) {
            if (item == null || item.state() == null || blank(item.sourceText()) || item.cartId() == null
                || item.searchTerm() == null || nameBeforeAmount(item.sourceText()).isBlank()
                || (!source.hasIndexedQuote(item.sourceText()) && (ingredientFields(item.sourceText()).size() != 1
                    || !quoteIn(source.ingredientsText(), item.sourceText())))
                || !seen.add(nameBeforeAmount(item.sourceText()))) {
                return rejectChoice("INGREDIENT_QUOTE");
            }
            List<Item> matchingCart = intent.items().stream().filter(i -> i.state() == ItemState.KNOWN
                && intent.excludedIngredients().stream().noneMatch(term -> aliases.matches(term, i.term()))
                && source.ingredientKey(item.sourceText())
                    .filter(key -> aliases.matches(key, i.term())).isPresent()).toList();
            boolean atHome = intent.homeIngredients().stream()
                .anyMatch(term -> source.ingredientKey(item.sourceText())
                    .filter(key -> aliases.matches(key, term)).isPresent());
            if (item.state() == IngredientState.IN_CART) {
                if (matchingCart.stream().noneMatch(i -> i.productId().equals(item.cartId()))) {
                    return rejectChoice("CART_ANCHOR");
                }
                var eligible = cart.stream().filter(p -> matchingCart.stream()
                    .anyMatch(i -> i.productId().equals(p.productId())))
                    .filter(p -> p.confirmedFor(source.ingredientKey(item.sourceText()).orElse(""), aliases))
                    .filter(p -> source.usableCartProduct(item.sourceText(), p.rawName(), aliases)).toList();
                if (eligible.stream().noneMatch(p -> p.productId().equals(item.cartId()))
                    || aliases.version() > 0 && eligible.size() > 1) {
                    result.add(new Ingredient(item.sourceText(), "", IngredientState.UNCERTAIN, ""));
                    continue;
                }
            } else if (aliases.version() > 0 && item.cartId().isEmpty() && atHome) {
                result.add(new Ingredient(item.sourceText(), "", IngredientState.AT_HOME, ""));
                continue;
            } else if (aliases.version() > 0 && item.cartId().isEmpty() && !matchingCart.isEmpty()
                && item.state() == IngredientState.NOT_FOUND_IN_CART) {
                result.add(resolveUnknown.apply(new Ingredient(item.sourceText(), "", IngredientState.UNCERTAIN, "")));
                continue;
            } else if (!item.cartId().isEmpty() || item.state() == IngredientState.AT_HOME && !atHome
                || item.state() == IngredientState.NOT_FOUND_IN_CART && (atHome || !matchingCart.isEmpty())) {
                return rejectChoice("INGREDIENT_STATE");
            }
            if (item.state() == IngredientState.NOT_FOUND_IN_CART) {
                String key = source.ingredientKey(item.sourceText()).orElse("");
                String term = purchaseTerm(key, item, messages, source);
                result.add(new Ingredient(item.sourceText(), "", item.state(), term));
            } else {
                var verified = new Ingredient(item.sourceText(), item.cartId(), item.state(), "");
                result.add(item.state() == IngredientState.UNCERTAIN && blank(item.purchaseFormQuote())
                    ? resolveUnknown.apply(verified) : verified);
            }
        }
        if (aliases.version() == 0 && result.stream().noneMatch(i -> i.state() == IngredientState.IN_CART)) {
            return rejectChoice("NO_CART_ANCHOR");
        }
        // 5. 모델이 빠뜨린 재료에는 색인 때 확보한 근거를 적용한다.
        for (var entry : source.ingredientEvidence()) {
            String quote = entry.quote();
            if (source.hasIndexedQuote(quote) && seen.add(nameBeforeAmount(quote))) {
                result.add(resolveUnknown.apply(new Ingredient(quote, "", IngredientState.UNCERTAIN, "")));
            }
        }
        if (result.stream().noneMatch(i -> i.state() == IngredientState.IN_CART)) {
            return missingCartAnchor(source, cart, aliases);
        }
        return Optional.of(new Choice(Status.MATCH, source.recipeId(), List.copyOf(raw.stepNumbers()),
            raw.answer(), List.copyOf(result)));
    }

    private static Optional<Choice> missingCartAnchor(RecipeSource source, List<CartProduct> cart,
                                                       IngredientAliases aliases) {
        boolean uncertainForm = source.ingredientEvidence() != null && source.ingredientEvidence().stream()
                .anyMatch(e -> cart.stream().anyMatch(p -> aliases.matches(e.key(), p.normalizedIngredientName())
                        && (!p.confirmedFor(e.key(), aliases)
                            || !source.usableCartProduct(e.quote(), p.rawName(), aliases))));
        return uncertainForm ? Optional.of(NO_MATCH) : rejectChoice("NO_CART_ANCHOR");
    }

    private static boolean conflictsWithConditions(RecipeSource source, Interpretation intent,
                                                  IngredientAliases aliases) {
        String whole = source.ingredientsText() + "\n" + String.join("\n", source.steps());
        return intent.excludedIngredients().stream()
            .flatMap(term -> aliases.names(term).stream()).anyMatch(source::usesIngredient)
            || intent.excludedTools().stream().anyMatch(term -> usesTool(whole, term))
            || intent.requiredIngredients().stream()
                .anyMatch(term -> aliases.names(term).stream().noneMatch(source::hasIngredient));
    }

    /** 같은 재료명을 가진 여러 상품이 있거나 사용자가 대상 재료에 조건을 붙였으면 미확인을 유지한다. */
    private static UnaryOperator<Ingredient> unknownResolver(boolean complete, RecipeSource source,
            List<CartProduct> cart, Interpretation intent, List<String> messages, IngredientAliases aliases) {
        if (!complete) {
            return UnaryOperator.identity();
        }
        return item -> {
            if (aliases.version() > 0 && source.ingredientKey(item.sourceText())
                .filter(key -> intent.homeIngredients().stream().anyMatch(term -> aliases.matches(key, term)))
                .isPresent()) {
                return new Ingredient(item.sourceText(), "", IngredientState.AT_HOME, "");
            }
            return LinkedIngredientOwnership.resolve(item, source, cart, messages.isEmpty(),
                entry -> intent.homeIngredients().stream().anyMatch(term -> aliases.matches(term, entry.key()))
                    || messages.stream().anyMatch(message -> aliases.names(entry.key()).stream()
                        .anyMatch(n -> mentions(message, n))), aliases);
        };
    }

    private static Optional<Choice> rejectChoice(String reason) {
        LOG.debug("recipe.choice rejected={}", reason);
        return Optional.empty();
    }

    /**
     * 답변에만 등장한 다른 후보의 전체 제목이면 true다. 저장된 응답도 같은 함수로 다시 확인할 수 있다.
     * 선택한 원문의 제목·재료·단계에 나오는 표현은 그 요리를 설명할 때 자연스럽게 다시 쓸 수 있다.
     */
    static boolean mentionsUnselectedCandidateTitle(String answer, RecipeSource selected,
                                                    List<RecipeSource> candidates) {
        String answerText = titleText(answer);
        List<String> original = Stream.concat(Stream.of(selected.title(), selected.ingredientsText(),
                selected.ingredientsText().replaceAll("(?<=\\p{L})(?=\\d)", " ")), selected.steps().stream())
            .map(RecipeChoiceValidator::titleText).toList();
        for (RecipeSource candidate : candidates) {
            String name = titleText(candidate.title());
            if (selected.recipeId().equals(candidate.recipeId()) || name.isEmpty()) {
                continue;
            }
            Pattern title = Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(name)
                + "(?:이라는|라는|이라고|라고|입니다|이에요|예요|이며|이고|이나|나|이랑|랑|보다|처럼|까지"
                + "|으로는|에서는|으로|에서|에는|에도|만|를|을|이|가|은|는|와|과|로|에|도|의)?(?![\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            if (title.matcher(answerText).find() && original.stream().noneMatch(s -> title.matcher(s).find())) {
                return true;
            }
        }
        return false;
    }

    /** 원문과 답변에서 제목을 같은 기준으로 찾도록 줄바꿈과 연속 공백을 한 칸으로 맞춘다. */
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

    /** 양옆의 글자가 붙어 있는 재료명 일부를 원문에서 잘라 인용하지 못하게 한다. */
    private static boolean quoteIn(String list, String quote) {
        return Pattern.compile("(?<![\\p{L}])" + Pattern.quote(quote) + "(?![\\p{L}\\p{N}])").matcher(list).find();
    }

    /** 재료 인용에서 수량이나 ‘약간’ 같은 분량을 떼어, 같은 재료를 비교할 이름을 반환한다. */
    private static String nameBeforeAmount(String quote) {
        return quote.replaceFirst("\\s*(?:\\d|\\s+(?:약간|적당량|조금)\\s*$).*", "").strip();
    }

    /** 사용자가 이 재료의 구매 형태를 지정한 경우만 검색용 일반명에 손질 표기를 붙인다. */
    private static String purchaseTerm(String key, Ingredient item, List<String> messages, RecipeSource source) {
        String term = item.searchTerm();
        String quote = item.purchaseFormQuote();
        if (key.isEmpty() || blank(quote) || !term.endsWith(" " + key)) {
            return key;
        }
        var otherNames = source.ingredientKeys().stream().filter(name -> !name.equals(key)).toList();
        boolean requested = messages.stream().filter(message -> message.contains(quote))
            .anyMatch(message -> mentions(quote, key) || Stream.of(message.split("[,，;.!?\\n]"))
                .anyMatch(clause -> clause.contains(quote) && otherNames.stream().noneMatch(n -> mentions(clause, n))));
        return requested ? term : key;
    }

    /** 괄호 안의 예시·세부 분량과 숫자 사이 쉼표를 원문 항목의 일부로 유지한다. */
    private static List<String> ingredientFields(String text) {
        List<String> fields = new ArrayList<>();
        int start = 0;
        int depth = 0;
        for (int pos = 0; pos < text.length(); pos++) {
            char ch = text.charAt(pos);
            if ("([（［".indexOf(ch) >= 0) {
                depth++;
            } else if (")]）］".indexOf(ch) >= 0) {
                if (depth == 0) {
                    return Collections.emptyList();
                }
                depth--;
            } else if (depth == 0 && ",，;\n".indexOf(ch) >= 0) {
                if (ch == ',' && pos > 0 && pos + 1 < text.length()
                    && Character.isDigit(text.charAt(pos - 1)) && Character.isDigit(text.charAt(pos + 1))) {
                    continue;
                }
                fields.add(text.substring(start, pos).strip());
                start = pos + 1;
            }
        }
        if (depth != 0) {
            return Collections.emptyList();
        }
        fields.add(text.substring(start).strip());
        return fields;
    }
}
