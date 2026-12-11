package com.barofarm.ai.recipe.selection;

import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.common.llm.PromptText;
import com.barofarm.ai.ingredient.IngredientAliases;
import com.barofarm.ai.ingredient.IngredientNames;
import com.barofarm.ai.recipe.selection.Interpretation.CartProduct;
import com.barofarm.ai.recipe.selection.Interpretation.ConditionEvidence;
import com.barofarm.ai.recipe.selection.Interpretation.Intent;
import com.barofarm.ai.recipe.selection.PurchaseGroup.PurchaseMatch;
import com.barofarm.ai.recipe.source.RecipeSource;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 장바구니 해석과 검색 원문 선택을 각각 구조화된 응답으로 받아 서버에서 대조한다. */
@Component
public class RecipeGrounding implements RecipeSelection {
    private static final String INTERPRET_PROMPT = PromptText.read("recipe/prompts/interpret-cart.txt");
    private static final String CHOOSE_PROMPT = PromptText.read("recipe/prompts/choose-source.txt");
    private static final String PURCHASE_PROMPT = PromptText.read("recipe/prompts/confirm-purchases.txt");

    private static final String ALIAS_GROUPS_PROMPT = PromptText.read("recipe/prompts/choose-alias-groups.txt");
    private static final String FIRST_WITH_EVIDENCE_PROMPT =
        PromptText.read("recipe/prompts/choose-first-with-evidence.txt");

    private record PromptStep(int number, String text) { }


    /** 입력 문자열의 인용 부호와 줄바꿈을 모델 데이터 배열 안에 보존한다. */
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 모델 호출, 응답 스키마, 타임아웃과 실패 처리를 담당하는 기존 관문. */
    private final LlmGateway gateway;
    private final String choiceModel;

    public RecipeGrounding(LlmGateway gateway, @Value("${baro.recipe.choice.model:}") String choiceModel) {
        this.gateway = gateway;
        this.choiceModel = choiceModel;
    }

    /** 구매 후보를 한꺼번에 판정한 모델 응답. results를 재료 ID로 나누어 검증한다. */
    public record PurchaseSelection(@JsonProperty(required = true) List<PurchaseResult> results) { }

    /** 부족 재료 하나에 대한 모델 응답. decisions에는 해당 재료의 구매 후보마다 판정이 하나씩 있어야 한다. */
    public record PurchaseResult(@JsonProperty(required = true) String ingredientId,
                                 @JsonProperty(required = true) List<PurchaseDecision> decisions) { }

    /**
     * 모델이 낸 상품별 구매 판정.
     *
     * @param productId 해당 재료의 검색 후보 ID
     * @param selected 모델이 이 상품을 구매 후보로 골랐는지 여부
     * @param evidenceField 선택한 근거의 위치. 채택하려면 NAME이어야 한다.
     * @param evidence 해당 상품의 판매명에서 인용한 구절
     */
    public record PurchaseDecision(@JsonProperty(required = true) String productId,
                                   @JsonProperty(required = true) Boolean selected,
                                   @JsonProperty(required = true) EvidenceField evidenceField,
                                   @JsonProperty(required = true) String evidence) { }

    /** 사용자가 이번 대화에서 말한 조건과 확인된 장바구니 상품만 검색에 전달한다. */
    public Optional<Interpretation> interpret(List<CartProduct> cart, List<String> messages) {
        if (cart.isEmpty()) {
            return Optional.empty();
        }
        var stored = cart.stream().map(CartProduct::indexedItem).toList();
        if (messages.isEmpty()) {
            return Optional.of(new Interpretation(Intent.RECOMMEND, stored, List.of(), List.of(),
                List.of(), List.of()));
        }
        String prompt = IngredientNames.INSTRUCTIONS + "\n" + INTERPRET_PROMPT
            + "\n장바구니 재료 " + json(stored) + "\n발화 " + json(messages);
        return gateway.call(LlmCallKind.INTERACTIVE, prompt, Interpretation.class, 0.0)
            .flatMap(raw -> checkInterpretation(List.of(), messages, raw))
            .map(result -> new Interpretation(result.intent(), stored, result.excludedIngredients(),
                result.homeIngredients(), result.requiredIngredients(), result.excludedTools(),
                result.conditionEvidence(), result.purchaseTarget()));
    }

    /** 원문 ID, 실제 보유 상품과 재료 인용을 검증한다. 잘못된 모델 출력은 빈 Optional로 구분한다. */
    public Optional<Choice> choose(List<CartProduct> cart, List<String> messages, Interpretation interpretation,
                                   List<RecipeSource> candidates) {
        return choose(cart, messages, interpretation, candidates, false);
    }

    @Override
    public Optional<Choice> choose(List<CartProduct> cart, List<String> messages, Interpretation interpretation,
                                   List<RecipeSource> candidates,
                                   boolean fullyClassifiedCart) {
        return choose(cart, messages, interpretation, candidates, fullyClassifiedCart, IngredientAliases.EMPTY);
    }

    @Override
    public Optional<Choice> choose(List<CartProduct> cart, List<String> messages, Interpretation interpretation,
                                   List<RecipeSource> candidates, boolean fullyClassifiedCart,
                                       IngredientAliases aliases) {
        // 1. 요청 경계 확인. 집 재료만 있는 요청과 검색 결과가 없는 요청에는 두 번째 호출이 필요 없다.
        var checked = checkInterpretation(cart, messages, interpretation);
        if (checked.isEmpty()) {
            return Optional.empty();
        }
        Interpretation intent = checked.get();
        if (intent.intent() == Intent.OUT_OF_SCOPE || intent.cartTerms().isEmpty() || candidates.isEmpty()) {
            return Optional.of(RecipeChoiceValidator.NO_MATCH);
        }
        // 2. 후보 원문과 실제 장바구니만 전달. 사용자와 출처가 건넨 문자열은 JSON 문자열로 인코딩한다.
        String prompt = CHOOSE_PROMPT + context(cart, messages)
            + "\n상품 해석 " + json(intent.items())
            + "\n조건 " + json(List.of(intent.excludedIngredients(), intent.homeIngredients(),
                intent.requiredIngredients(), intent.excludedTools()))
            + "\n후보 " + json(candidates.stream().map(c -> List.of(c.recipeId(), c.title(),
                c.ingredientsText(), IntStream.range(0, c.steps().size())
                    .mapToObj(i -> new PromptStep(i + 1, c.steps().get(i))).toList(),
                    c.ingredientEvidence() == null ? List.of() : c.ingredientEvidence())).toList());
        var terms = new java.util.LinkedHashSet<>(intent.cartTerms());
        terms.addAll(intent.requiredIngredients());
        terms.addAll(intent.excludedIngredients());
        terms.addAll(intent.homeIngredients());
        var groups = aliases.groups(terms).stream().filter(names -> names.size() > 1).toList();
        if (!groups.isEmpty()) {
            prompt += ALIAS_GROUPS_PROMPT.formatted(json(groups));
        }
        if (aliases.version() > 0 && messages.isEmpty() && fullyClassifiedCart
            && candidates.stream().allMatch(c -> c.ingredientEvidence() != null && !c.ingredientEvidence().isEmpty())) {
            prompt += FIRST_WITH_EVIDENCE_PROMPT;
        }
        // 3. 참조와 원문 대조. 유효한 NO_MATCH와 계약 오류를 호출자가 구분할 수 있게 한다.
        return gateway.callInteractive(prompt, Choice.class, choiceModel)
            .flatMap(choice -> RecipeChoiceValidator.validate(choice, intent, candidates, messages,
                cart, fullyClassifiedCart, aliases));
    }

    /** 모든 부족 재료의 후보를 한 번에 판정한다. 응답이 입력과 대응해야 구매 카드에 쓸 수 있다. */
    public Map<String, List<PurchaseMatch>> confirmPurchases(List<PurchaseGroup> groups, List<String> messages,
                                                              List<String> recipeSteps) {
        if (groups.stream().allMatch(group -> group.candidates().isEmpty())) {
            return Map.of();
        }
        String prompt = PURCHASE_PROMPT
            + json(Map.of("ingredients", groups, "messages", messages, "recipeSteps", recipeSteps));
        return gateway.call(LlmCallKind.INTERACTIVE, prompt, PurchaseSelection.class, 0.0)
            .map(selection -> checkedPurchases(groups, selection)).orElseGet(Map::of);
    }

    /** 입력한 재료마다 응답이 정확히 한 묶음인지 확인한다. 잘못된 묶음은 빼고 나머지 재료의 결과를 반환한다. */
    private static Map<String, List<PurchaseMatch>> checkedPurchases(List<PurchaseGroup> groups,
                                                                    PurchaseSelection selection) {
        if (selection.results() == null) {
            return Map.of();
        }
        var byIngredient = selection.results().stream()
            .filter(Objects::nonNull).filter(result -> !blank(result.ingredientId()))
            .collect(Collectors.groupingBy(PurchaseResult::ingredientId));
        Map<String, List<PurchaseMatch>> accepted = new HashMap<>();
        for (PurchaseGroup group : groups) {
            var results = byIngredient.getOrDefault(group.ingredientId(), List.of());
            if (results.size() == 1) {
                checkedDecisions(group, results.getFirst().decisions())
                    .ifPresent(matches -> accepted.put(group.ingredientId(), matches));
            }
        }
        return Map.copyOf(accepted);
    }

    /**
     * 후보 ID와 판정이 일대일로 대응하는지 확인한다.
     *
     * @return 대응이 깨지면 빈 Optional, 대응은 맞지만 채택할 후보가 없으면 빈 목록을 담은 Optional
     */
    private static Optional<List<PurchaseMatch>> checkedDecisions(PurchaseGroup group,
                                                                   List<PurchaseDecision> decisions) {
        if (decisions == null || decisions.size() != group.candidates().size()) {
            return Optional.empty();
        }
        Map<String, CartProduct> remaining = new HashMap<>();
        group.candidates().forEach(product -> remaining.put(product.productId(), product));
        List<PurchaseMatch> matches = new ArrayList<>();
        for (PurchaseDecision decision : decisions) {
            if (decision == null || decision.selected() == null) {
                return Optional.empty();
            }
            // 판정을 읽으면서 ID를 지우면 모델이 같은 상품을 두 번 돌려준 경우도 잡을 수 있다.
            CartProduct product = remaining.remove(decision.productId());
            if (product == null) {
                return Optional.empty();
            }
            if (decision.selected() && product.containsQuote(decision.evidenceField(), decision.evidence())) {
                matches.add(new PurchaseMatch(product.productId(), decision.evidenceField(), decision.evidence()));
            }
        }
        return Optional.of(List.copyOf(matches));
    }

    /** 상품별 저장값과 사용자 조건을 실제 입력에 대조한다. */
    private static Optional<Interpretation> checkInterpretation(List<CartProduct> cart, List<String> messages,
                                                               Interpretation raw) {
        // 1. 상품별 응답 수가 맞고 모델이 추출한 사용자 조건을 실제 발화에서 찾을 수 있는지 확인한다.
        if (raw == null || raw.intent() == null || raw.items() == null || raw.items().size() != cart.size()
            || (raw.intent() == Intent.PURCHASE_INGREDIENT && (blank(raw.purchaseTarget())
                || !fromMessages(List.of(raw.purchaseTarget()), messages)))
            || !fromMessages(raw.excludedIngredients(), messages, raw.conditionEvidence())
            || !fromMessages(raw.excludedTools(), messages)
            || !fromMessages(raw.homeIngredients(), messages, raw.conditionEvidence())
            || !fromMessages(raw.requiredIngredients(), messages, raw.conditionEvidence())) {
            return Optional.empty();
        }
        // 상품별 판정은 색인에서 읽은 값이어야 한다.
        var items = cart.stream().map(CartProduct::indexedItem).toList();
        if (!items.equals(raw.items())) {
            return Optional.empty();
        }
        var evidence = new ArrayList<ConditionEvidence>();
        if (raw.conditionEvidence() != null) {
            raw.conditionEvidence().stream().filter(Objects::nonNull)
                .map(e -> new ConditionEvidence(IngredientNames.name(e.key()), e.quote())).forEach(evidence::add);
        }
        for (var terms : List.of(raw.excludedIngredients(), raw.homeIngredients(), raw.requiredIngredients())) {
            for (String term : terms) {
                if (!IngredientNames.name(term).equals(term) && messages.stream().anyMatch(m -> mentions(m, term))) {
                    evidence.add(new ConditionEvidence(IngredientNames.name(term), term));
                }
            }
        }
        return Optional.of(new Interpretation(raw.intent(), List.copyOf(items),
            conditionKeys(raw.excludedIngredients()), conditionKeys(raw.homeIngredients()),
            conditionKeys(raw.requiredIngredients()), raw.excludedTools(), evidence,
            raw.intent() == Intent.PURCHASE_INGREDIENT ? raw.purchaseTarget() : ""));
    }

    private static List<String> conditionKeys(List<String> terms) {
        return terms.stream().map(IngredientNames::name).distinct().toList();
    }

    /** 저장된 답변과 실시간 응답에 같은 후보 제목 검사를 적용한다. */
    public static boolean mentionsUnselectedCandidateTitle(String answer, RecipeSource selected,
                                                           List<RecipeSource> candidates) {
        return RecipeChoiceValidator.mentionsUnselectedCandidateTitle(answer, selected, candidates);
    }

    /** 사용자 조건 목록에 중복이 없고 모든 항목을 실제 발화에서 찾을 수 있는지 검사한다. 빈 목록은 유효하다. */
    private static boolean fromMessages(List<String> terms, List<String> messages) {
        return fromMessages(terms, messages, List.of());
    }

    private static boolean fromMessages(List<String> terms, List<String> messages, List<ConditionEvidence> evidence) {
        return terms != null && new HashSet<>(terms).size() == terms.size()
            && terms.stream().allMatch(t -> !blank(t) && supportedCondition(t, messages, evidence));
    }

    private static boolean supportedCondition(String term, List<String> messages, List<ConditionEvidence> evidence) {
        if (evidence != null) {
            var cited = evidence.stream().filter(e -> e != null && term.equals(e.key())).toList();
            if (!cited.isEmpty()) {
                return cited.stream().anyMatch(e -> !blank(e.quote())
                    && IngredientNames.form(IngredientNames.name(term)).equals(IngredientNames.form(e.quote()))
                    && messages.stream().anyMatch(m -> hasConditionQuote(m, e.quote())));
            }
        }
        return messages.stream().anyMatch(m -> hasConditionQuote(m, term));
    }

    private static boolean hasConditionQuote(String message, String quote) {
        if (blank(message) || blank(quote)) {
            return false;
        }
        var matches = mentionPattern(quote).matcher(message);
        while (matches.find()) {
            String tail = message.substring(matches.start() + quote.length()).stripLeading();
            if (!IngredientNames.startsWithFormLabel(tail)) {
                return true;
            }
        }
        return false;
    }

    /** 한국어 조사가 붙은 재료명은 허용한다. '김'이 '김치'와 일치하는 부분문자열 판정을 막는다. */
    static boolean mentions(String value, String term) {
        return !blank(value) && !blank(term) && mentionPattern(term).matcher(value).find();
    }

    private static Pattern mentionPattern(String term) {
        return Pattern.compile("(?<![\\p{L}])" + Pattern.quote(term)
            + "(?:으로는|에서는|으로|에서|에는|에도|만|를|을|이|가|은|는|와|과|로|에|도|의|랑)?(?![\\p{L}])");
    }

    /** 판매 상품 목록과 시간순 발화를 별도 JSON 배열로 만들어 프롬프트에 붙인다. */
    private static String context(List<CartProduct> cart, List<String> messages) {
        return "\n상품 " + json(cart) + "\n발화 " + json(messages);
    }

    /** 상품 정보와 사용자 발화를 JSON 문자열로 직렬화한다. */
    private static String json(Object values) {
        return JSON.valueToTree(values).toString();
    }

    /** 선택 필드가 null이면 문자열 비교에 사용할 빈 문자열을 반환한다. */
    static String text(String value) {
        return value == null ? "" : value;
    }

    /** 모델 응답에서 누락된 문자열과 공백뿐인 문자열을 모두 빈 값으로 취급한다. */
    static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
