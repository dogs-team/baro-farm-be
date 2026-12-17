package com.barofarm.ai.recipe.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.schema.EvidenceField;
import com.barofarm.ai.recipe.schema.RecipeChoice;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeChoice.Status;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.ConditionEvidence;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Item;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.ItemState;
import com.barofarm.ai.recipe.schema.SourceSelection;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** 모델이 고른 요리와 조리 단계, 재료별 보유 상태를 원문과 장바구니에 대조한다. */
class RecipeAiServiceTest {
    private final LlmGateway gateway = mock(LlmGateway.class);

    /** 모델에 넘기는 상품 정보를 ID·판매명·분류명으로 제한한다. */
    @Test
    void modelProductContainsOnlyApprovedFields() {
        var data = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(
            new CartProduct("A", "농가 비법 양념", "케첩", "토마토케첩"));
        assertThat(data.properties()).extracting(java.util.Map.Entry::getKey)
            .containsExactlyInAnyOrder("productId", "rawName", "category");
    }

    private final RecipeAiService grounding = new RecipeAiService(gateway, "gpt-6.1-terra");
    private final List<CartProduct> cart = List.of(new CartProduct("A", "햇감자 4kg", "감자·고구마", "감자"));
    private final Item potato = cart.getFirst().indexedItem();
    private final List<String> messages = List.of("집에 두부도 있어");
    private final RecipeInterpretation interpreted = new RecipeInterpretation(Intent.RECOMMEND, List.of(potato),
        List.of(), List.of("두부"), List.of(), List.of());
    private final RecipeDocument source = new RecipeDocument("R", "감자 조림", "감자 100g, 두부 50g, 새우젓 1큰술, 김치 5g",
        List.of("감자와 두부를 끓인다.", "새우젓을 넣는다."), "https://example.org/recipe", "출처", "test",
        "hash", 1, null, null, "ko-v2",
        List.of("감자", "두부", "새우젓", "김치"), List.of(),
        List.of(e("감자", "감자 100g"), e("두부", "두부 50g"), e("새우젓", "새우젓 1큰술"), e("김치", "김치 5g")), List.of());
    private final Ingredient anchor = new Ingredient("감자 100g", "A", IngredientState.IN_CART, "");

    @Test
    void indexedCartUsesSavedKeysAndRequiresQuotesForConditionAliases() {
        assertThat(grounding.interpretSingle(cart, null)).isEmpty();
        assertThat(grounding.interpretSingle(cart, "   ")).isEmpty();
        verifyNoInteractions(gateway);
        var condition = new ConditionEvidence("옥수수", "찰옥수수");
        var raw = new RecipeInterpretation(Intent.RECOMMEND, List.of(), List.of("옥수수"), List.of(), List.of(), List.of(),
            List.of(condition));
        reply(RecipeInterpretation.class, raw);
        assertThat(grounding.interpretSingle(cart, "찰옥수수는 빼줘")).get().satisfies(i -> {
            assertThat(i.items()).containsExactly(potato);
            assertThat(i.excludedIngredients()).containsExactly("옥수수");
        });
        assertThat(grounding.interpretSingle(cart, "양파는 빼줘")).isEmpty();
    }

    @Test
    @DisplayName("모델이 재료 인용을 잘못 제시하면 발화에 재료명이 따로 있어도 거절한다")
    void invalidQuoteDoesNotFallBackToIngredientName() {
        var wrongQuote = new ConditionEvidence("옥수수", "찰옥수수");
        var raw = new RecipeInterpretation(Intent.RECOMMEND, List.of(), List.of("옥수수"), List.of(),
            List.of(), List.of(), List.of(wrongQuote));
        reply(RecipeInterpretation.class, raw);

        assertThat(grounding.interpretSingle(cart, "옥수수는 빼줘")).isEmpty();
    }

    @Test
    @DisplayName("발화에 없는 선호 구절만 버리고 손질한 재료의 검색명과 실제 표현은 함께 보존한다")
    void keepsOriginalIngredientWordingWhenPreferenceIsUnsupported() {
        var raw = new RecipeInterpretation(Intent.RECOMMEND, List.of(), List.of(), List.of("다진 마늘"),
            List.of("감자"), List.of(), List.of(), "매콤한 국물");
        reply(RecipeInterpretation.class, raw);

        var result = grounding.interpretSingle(cart, "다진 마늘은 집에 있고 감자는 꼭 넣어 줘").orElseThrow();

        assertThat(result.items()).containsExactly(potato);
        assertThat(result.homeIngredients()).containsExactly("마늘");
        assertThat(result.requiredIngredients()).containsExactly("감자");
        assertThat(result.conditionEvidence()).containsExactly(new ConditionEvidence("마늘", "다진 마늘"));
        assertThat(result.semanticQuery()).isEmpty();
    }

    @Test
    @DisplayName("장바구니와 상품 수가 같아도 상품 ID가 다르면 원문 선택 모델을 호출하지 않는다")
    void mismatchedProductStopsBeforeChoice() {
        var differentPotato = new CartProduct("B", "햇감자 4kg", "감자·고구마", "감자");

        var result = grounding.choose(List.of(differentPotato), messages, interpreted, List.of(source));

        assertThat(result).isEmpty();
        verifyNoInteractions(gateway);
    }

    @Test
    void missingIndexedIngredientDoesNotUseProductName() {
        var cartItem = new CartProduct("P", "국산 고추 100g", "고춧가루");
        reply(RecipeInterpretation.class, interpretation(List.of()));
        assertThat(grounding.interpretSingle(List.of(cartItem), "요리 추천해 줘")).get().satisfies(result -> {
            assertThat(result.items().getFirst().state()).isEqualTo(ItemState.UNKNOWN);
            assertThat(result.cartTerms()).isEmpty();
        });
    }

    @Test
    void conditionCannotSwitchBetweenFreshAndSauce() {
        for (var condition : List.of(new ConditionEvidence("토마토케첩", "토마토"),
            new ConditionEvidence("토마토", "토마토 케첩"))) {
            var raw = new RecipeInterpretation(Intent.RECOMMEND, List.of(), List.of(condition.key()), List.of(),
                List.of(), List.of(), List.of(condition));
            reply(RecipeInterpretation.class, raw);
            assertThat(grounding.interpretSingle(cart, condition.quote() + "은 빼줘")).isEmpty();
        }
        var partial = new RecipeInterpretation(Intent.RECOMMEND, List.of(), List.of("토마토"), List.of(),
            List.of(), List.of());
        reply(RecipeInterpretation.class, partial);
        assertThat(grounding.interpretSingle(cart, "토마토 케첩은 빼줘")).isEmpty();
    }

    @Test
    @DisplayName("사용자 조건 응답이 색인된 재료를 바꾸려 하면 거절한다")
    void conditionResponseCannotReplaceIndexedItems() {
        reply(RecipeInterpretation.class, interpreted);
        assertThat(grounding.interpretSingle(cart, messages.getFirst())).isEmpty();
        reply(RecipeInterpretation.class, new RecipeInterpretation(Intent.RECOMMEND, List.of(),
            List.of(), List.of("두부"), List.of(), List.of()));
        assertThat(grounding.interpretSingle(cart, messages.getFirst())).get().satisfies(result -> {
            assertThat(result.items()).containsExactly(potato);
            assertThat(result.homeIngredients()).containsExactly("두부");
        });
    }

    @Test
    @DisplayName("조회한 상품의 판매명이 모호해도 다른 재료의 보유 상태와 검색어를 보존한다")
    void ambiguousCartProductDoesNotHideOtherIngredients() {
        var mixedCart = List.of(cart.getFirst(), new CartProduct("B", "오늘의 꾸러미", "기타"));
        var unknown = new Item("B", ItemState.UNKNOWN, "", EvidenceField.NONE, "");
        var request = new RecipeInterpretation(Intent.RECOMMEND, List.of(potato, unknown), List.of(),
            List.of("두부"), List.of(), List.of());
        var missing = new Ingredient("새우젓 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "새우젓");
        var uncertain = new Ingredient("김치 5g", "", IngredientState.UNCERTAIN, "");
        var atHome = new Ingredient("두부 50g", "", IngredientState.AT_HOME, "");
        proposed = choice(List.of(anchor, missing, uncertain, atHome));
        assertThat(verifyIngredients(mixedCart, messages, request, List.of(source))).get()
            .extracting(RecipeChoice::ingredients).isEqualTo(List.of(anchor, missing, uncertain, atHome));
    }

    @Test
    @DisplayName("장바구니와 연결된 동의어가 있을 때만 보조 지시문을 붙인다")
    void choiceIncludesAliasInstructions() {
        var aliases = new IngredientAliases(1, List.of(List.of("감자", "감저")));
        var intent = interpretation(List.of(potato));
        grounding.choose(cart, List.of("요리 추천해 줘"), intent, List.of(source), true, aliases);
        grounding.choose(cart, List.of("요리 추천해 줘"), intent, List.of(source), true, IngredientAliases.EMPTY);

        var prompt = ArgumentCaptor.forClass(String.class);
        verify(gateway, org.mockito.Mockito.times(2))
            .callInteractive(prompt.capture(), eq(SourceSelection.class), eq("gpt-6.1-terra"));
        var first = prompt.getAllValues().getFirst();
        var plain = prompt.getAllValues().getLast();
        assertThat(first).startsWith(plain + "\n같은 식재료로 확인된 표기 그룹 [[\"감자\",\"감저\"]]")
            .doesNotContain("이번 첫 추천은 서버가").doesNotEndWith("\n");
        assertThat(plain).doesNotContain("같은 식재료로 확인된 표기 그룹", "이번 첫 추천은 서버가");
    }

    @Test
    void multilineSourceStepHasOneExplicitEvidenceNumber() throws Exception {
        var recipe = new RecipeDocument("R", "감자", "감자 100g", List.of("감자를 씻는다.\n감자를 익힌다."),
            "", "", "test", "hash", 1, null, null, "ko-v2",
            List.of("감자"), List.of(),
            List.of(e("감자", "감자 100g")), List.of());
        grounding.choose(cart, List.of(), interpretation(List.of(potato)), List.of(recipe));

        var prompt = ArgumentCaptor.forClass(String.class);
        verify(gateway).callInteractive(prompt.capture(), eq(SourceSelection.class), eq("gpt-6.1-terra"));
        String input = prompt.getValue();
        String candidateJson = input.substring(input.lastIndexOf("\n후보 ") + "\n후보 ".length());
        assertThat(candidateJson).isEqualTo("""
            [["R","감자","감자 100g",[{"number":1,"text":"감자를 씻는다.\\n감자를 익힌다."}],\
            [{"key":"감자","quote":"감자 100g","form":"INGREDIENT"}]]]""");
        var candidates = new com.fasterxml.jackson.databind.ObjectMapper().readTree(candidateJson);
        var steps = candidates.get(0).get(3);
        assertThat(steps.size()).isOne();
        assertThat(steps.get(0).path("number").asInt()).isOne();
        assertThat(steps.get(0).path("text").asText()).isEqualTo(recipe.steps().getFirst());
    }

    @Test
    void freshCornMatchesKernelsButNotStarchOrSnacks() {
        var products = List.of(new CartProduct("C", "옥수수/단옥수수", "채소", "옥수수"));
        var intent = interpretation(List.of(products.getFirst().indexedItem()));
        for (String quote : List.of("옥수수알 30g", "강원도찰옥수수 알맹이 80g", "옥수수전분 1작은술", "옥수수 전분 1작은술", "옥수수깡 30g")) {
            String key = quote.contains("알") ? "옥수수" : quote.contains("전분") ? "옥수수전분" : "옥수수깡";
            var recipe = sourceWithIngredients(quote, e(key, quote));
            proposed = choice(List.of(new Ingredient(quote, "C", IngredientState.IN_CART, "")));
            var checked = verifyIngredients(products, List.of(), intent, List.of(recipe));
            assertThat(checked.isPresent()).as(quote).isEqualTo(quote.contains("알"));
        }
    }

    @Test
    @DisplayName("원문에 새우젓으로 색인된 재료는 모델이 새우로 줄여도 새우젓으로 검색한다")
    void indexedIngredientOverridesModelPurchaseName() {
        var shrimp = new Ingredient("새우젓 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "새우");
        var tofu = new Ingredient("두부 50g", "", IngredientState.AT_HOME, "");
        var kimchi = new Ingredient("김치 5g", "", IngredientState.NOT_FOUND_IN_CART, "김치");
        proposed = choice(List.of(anchor, tofu, shrimp, kimchi));
        assertThat(verifyIngredients(cart, messages, interpreted, List.of(source))).get().satisfies(chosen -> {
            assertThat(chosen.ingredients()).containsExactly(anchor, tofu,
                new Ingredient("새우젓 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "새우젓"), kimchi);
            assertThat(chosen.stepNumbers()).containsExactly(1);
        });
    }

    @Test
    @DisplayName("후보 밖 ID·허위 인용·중복 재료와 실제 장바구니 근거가 없는 응답을 거절한다")
    void groundingRejectsInventedQuotesIdsAndOverlappingIngredientClaims() {
        for (var invalid : List.of(
            new RecipeChoice(Status.MATCH, "다른원문", List.of(1), "답", List.of(anchor)),
            new RecipeChoice(Status.MATCH, "R", List.of(3), "답", List.of(anchor)),
            choice(List.of(new Ingredient("감자 1톤", "A", IngredientState.IN_CART, ""))),
            choice(List.of(anchor, new Ingredient("김", "", IngredientState.NOT_FOUND_IN_CART, "김"))),
            choice(List.of(anchor, new Ingredient("감자", "", IngredientState.NOT_FOUND_IN_CART, "감자"))),
            choice(List.of(anchor, new Ingredient("두부 50g", "A", IngredientState.IN_CART, ""))),
            choice(List.of(new Ingredient("두부 50g", "", IngredientState.AT_HOME, ""))),
            new RecipeChoice(Status.NO_MATCH, "R", List.of(), "", List.of()))) {
            proposed = invalid;
            assertThat(verifyIngredients(cart, messages, interpreted, List.of(source))).isEmpty();
        }
    }

    @Test
    @DisplayName("필요 없다고 한 믹서를 원문 단계에서 쓰면 요리를 보류한다")
    void groundingAbstainsWhenExcludedEquipmentIsUsedInAStep() {
        var request = new RecipeInterpretation(Intent.RECOMMEND, List.of(potato), List.of(),
            List.of(), List.of(), List.of("믹서"));
        var usesMixer = new RecipeDocument("R", "감자 수프", "감자 100g", List.of("믹서로 간다."),
            "https://example.org/recipe", "출처", "test", "hash", 1, null, null, "ko-v2",
            List.of("감자"), List.of(),
            List.of(e("감자", "감자 100g")), List.of());
        proposed = choice(List.of(anchor));
        assertThat(verifyIngredients(cart, List.of("믹서 없이"), request, List.of(usesMixer)))
            .contains(new RecipeChoice(Status.NO_MATCH, "", List.of(), "", List.of()));
    }

    @Test
    @DisplayName("같은 인용에 두 재료를 담거나 분량만 인용한 응답을 거절한다")
    void groundingRejectsJoinedIngredientsAndQuantityOnlyQuotes() {
        var wrongAnchor = new Ingredient("감자 100g, 두부 50g", "A", IngredientState.IN_CART, "");
        var amount = new Ingredient("100g", "", IngredientState.UNCERTAIN, "");
        for (var ingredients : List.of(List.of(wrongAnchor), List.of(anchor, amount))) {
            proposed = choice(ingredients);
            assertThat(verifyIngredients(cart, messages, interpreted, List.of(source))).isEmpty();
        }
    }

    @Test
    @DisplayName("원문에 있는 단일 인용의 근거가 없거나 두 건이면 미확인 상태를 유지한다")
    void uncertainQuoteRequiresOneEvidenceEntryForAutomaticResolution() {
        var potatoEvidence = e("감자", "감자 100g");
        var egg = e("달걀", "달걀 1개");
        var uncertain = new Ingredient("달걀 1개", "", IngredientState.UNCERTAIN, "");
        proposed = choice(List.of(anchor, uncertain));

        for (var recipe : List.of(
            sourceWithIngredients("감자 100g, 달걀 1개", potatoEvidence),
            sourceWithIngredients("감자 100g, 달걀 1개", potatoEvidence, egg, egg),
            sourceWithIngredients("감자 100g, 달걀 1개", potatoEvidence, egg, e("메추리알", "달걀 1개")))) {
            var chosen = verifyIngredients(cart, List.of(), interpretation(List.of(potato)), List.of(recipe), true);
            assertThat(chosen).as("%s", recipe.ingredientEvidence()).get()
                .extracting(RecipeChoice::ingredients).isEqualTo(List.of(anchor, uncertain));
        }
    }

    @Test
    @DisplayName("상품 이름의 줄바꿈·중괄호는 프롬프트의 구조를 바꾸지 않는다")
    void groundingKeepsUntrustedTextInTheDataArray() {
        grounding.interpretSingle(List.of(new CartProduct("A", "감자\n{판매자메모}", "감자·고구마")), "{요구}");
        var captured = ArgumentCaptor.forClass(String.class);
        verify(gateway).call(eq(LlmCallKind.INTERACTIVE), captured.capture(), eq(RecipeInterpretation.class));
        assertThat(captured.getValue()).doesNotContain("description", "identityFacts", "DESCRIPTION")
            .doesNotContain("{판매자메모}").contains("[\"{요구}\"]");
    }

    @Test
    @DisplayName("나열된 재료에서 새우젓을 응답하지 않으면 원문 표기로 추가하고 구매 카드를 비운다")
    void missingListedIngredientIsUncertain() {
        var raw = sourceWithIngredients("감자 1개, 새우젓 1큰술", e("감자", "감자 1개"), e("새우젓", "새우젓 1큰술"));
        var owned = new Ingredient("감자 1개", "A", IngredientState.IN_CART, "");
        proposed = choice(List.of(owned));

        assertThat(verifyIngredients(cart, messages, interpreted, List.of(raw))).get()
            .extracting(RecipeChoice::ingredients).isEqualTo(List.of(owned,
                new Ingredient("새우젓 1큰술", "", IngredientState.UNCERTAIN, "")));
    }

    @Test
    @DisplayName("그룹·괄호 설명·천 단위 숫자와 자유 문장을 새 재료로 분리하지 않는다")
    void missingListedIngredientsRespectQuantitiesGroupsAndFreeText() {
        var raw = sourceWithIngredients("[주재료]\n감자 1,000g(껍질 제거, 물기 제거)\n"
            + "양념: 간장 1큰술, 후추 약간\n두 재료를 섞어 취향에 따라 간한다, 남으면 추가로 1큰술",
            e("감자", "감자 1,000g(껍질 제거, 물기 제거)"), e("간장", "간장 1큰술"), e("후추", "후추 약간"));
        var owned = new Ingredient("감자 1,000g(껍질 제거, 물기 제거)", "A", IngredientState.IN_CART, "");
        proposed = choice(List.of(owned));

        assertThat(verifyIngredients(cart, messages, interpreted, List.of(raw))).get()
            .extracting(RecipeChoice::ingredients).isEqualTo(List.of(owned,
                new Ingredient("간장 1큰술", "", IngredientState.UNCERTAIN, ""),
                new Ingredient("후추 약간", "", IngredientState.UNCERTAIN, "")));
    }

    @Test
    @DisplayName("선택하지 않은 후보 제목까지 답변에 소개하면 한 편도 노출하지 않는다")
    void otherCandidateTitleInAnswerAbstains() {
        var alternative = candidateWithTitle("고구마 강정");
        for (String answer : List.of("감자 조림을 추천해요. 고구마 강정도 만들 수 있어요.",
            "다른 후보는 고구마 강정이에요.")) {
            var response = new RecipeChoice(Status.MATCH, source.recipeId(), List.of(1), answer, List.of(anchor));
            proposed = response;
            assertThat(verifyIngredients(cart, messages, interpreted, List.of(source, alternative))).isEmpty();
        }
    }

    @Test
    @DisplayName("선택한 원문 제목·재료·단계와 겹치거나 더 긴 단어의 일부인 후보명은 허용한다")
    void sourceOverlapAndPartialTitleDoNotRejectGroundedAnswer() {
        var selected = new RecipeDocument("R", "감자 조림 정식", "감자 100g, 김치 5g",
            List.of("매실 청을 한 숟가락 넣는다.", "감자전병을 곁들인다."),
            "https://example.org/recipe", "개발용 출처", "test", "hash", 11, null, null, "ko-v2",
            List.of("감자", "김치"), List.of(),
            List.of(e("감자", "감자 100g"), e("김치", "김치 5g")), List.of());
        String answer = "감자 조림 정식에는 김치와 매실 청을 쓰고 감자전병을 곁들여요.";
        for (String title : List.of("감자 조림 정식", "감자 조림", "김치", "매실 청", "감자전")) {
            var response = new RecipeChoice(Status.MATCH, selected.recipeId(), List.of(1, 2), answer, List.of(anchor));
            proposed = response;
            assertThat(verifyIngredients(cart, messages, interpreted, List.of(selected, candidateWithTitle(title))))
                .get().extracting(RecipeChoice::answer).isEqualTo(answer);
        }
    }

    @Test
    @DisplayName("넓은 카테고리와 판매명에 없는 인용만으로 골든에그를 감자로 확정하지 않는다")
    void categoryAloneCannotGroundTheProduct() {
        var ambiguous = new CartProduct("A", "골든에그 4kg", "감자·고구마");

        reply(RecipeInterpretation.class, interpretation(List.of()));
        assertThat(grounding.interpretSingle(List.of(ambiguous), "요리 추천해 줘")).get()
            .satisfies(result -> {
                assertThat(result.items().getFirst().state()).isEqualTo(ItemState.UNKNOWN);
                assertThat(result.cartTerms()).isEmpty();
            });
    }

    private static RecipeDocument candidateWithTitle(String title) {
        return new RecipeDocument("ALT", title, "고구마 100g", List.of("익힌다."),
            "https://example.org/alternative", "개발용 출처", "test", "hash", 12, null, null, "ko-v2",
            List.of("고구마"), List.of(),
            List.of(e("고구마", "고구마 100g")), List.of());
    }

    @Test
    @DisplayName("같은 레시피에 감자가 있어도 감자전분 구절을 장바구니 감자로 인용할 수 없다")
    void cartIngredientMustMatchTheKeyAttachedToTheQuotedText() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().disable(
            com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        var doc = mapper.valueToTree(sourceWithIngredients("감자 1개, 감자 전분 1큰술"));
        var object = (com.fasterxml.jackson.databind.node.ObjectNode) doc;
        object.put("normalizationVersion", "ko-v1");
        object.putArray("ingredientKeys").add("감자").add("감자전분");
        var evidence = object.putArray("ingredientEvidence");
        evidence.addObject().put("key", "감자").put("quote", "감자 1개");
        evidence.addObject().put("key", "감자전분").put("quote", "감자 전분 1큰술");
        var recipe = mapper.treeToValue(object, RecipeDocument.class);
        var request = interpretation(List.of(potato));
        var actualPotato = new Ingredient("감자 1개", "A", IngredientState.IN_CART, "");
        var starch = new Ingredient("감자 전분 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "감자전분");
        proposed = choice(List.of(actualPotato, starch));
        assertThat(verifyIngredients(cart, List.of(), request, List.of(recipe))).isPresent();

        var wrongQuote = new Ingredient("감자 전분 1큰술", "A", IngredientState.IN_CART, "");
        proposed = choice(List.of(actualPotato, wrongQuote));
        assertThat(verifyIngredients(cart, List.of(), request, List.of(recipe))).isEmpty();
    }

    @Test
    @DisplayName("토마토 제외는 케첩 요리를 허용하고 케첩이나 단계의 마늘을 제외하면 보류한다")
    void selectedRecipeHonorsVerifiedExclusionsFromIngredientsAndSteps() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().disable(
            com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        var doc = mapper.valueToTree(sourceWithIngredients("감자 100g, 토마토케첩 1큰술"));
        var object = (com.fasterxml.jackson.databind.node.ObjectNode) doc;
        object.setAll((com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree("""
            {"steps":["다진 마늘을 넣고 익힌다."],
             "normalizationVersion":"ko-v2","ingredientKeys":["감자","토마토케첩"],
             "ingredientEvidence":[{"key":"감자","quote":"감자 100g"},{"key":"토마토케첩","quote":"토마토케첩 1큰술"}],
             "stepIngredientKeys":["마늘"],
             "stepIngredientEvidence":[{"stepNumber":1,"key":"마늘","quote":"다진 마늘"}]}
            """));
        var recipe = mapper.treeToValue(object, RecipeDocument.class);
        var ketchup = new Ingredient("토마토케첩 1큰술", "", IngredientState.NOT_FOUND_IN_CART, "토마토케첩");
        var selected = choice(List.of(anchor, ketchup));
        proposed = selected;
        assertThat(verifyIngredients(cart, List.of(), interpretation(List.of(potato)), List.of(recipe)))
            .get().extracting(RecipeChoice::status).isEqualTo(Status.MATCH);

        var noTomato = new RecipeInterpretation(Intent.RECOMMEND, List.of(potato), List.of("토마토"),
            List.of(), List.of(), List.of());
        assertThat(verifyIngredients(cart, List.of("토마토 빼줘"), noTomato, List.of(recipe)))
            .get().extracting(RecipeChoice::status).isEqualTo(Status.MATCH);

        for (String excluded : List.of("토마토케첩", "마늘")) {
            var request = new RecipeInterpretation(Intent.RECOMMEND, List.of(potato), List.of(excluded),
                List.of(), List.of(), List.of());
            assertThat(verifyIngredients(cart, List.of(excluded + " 빼줘"), request, List.of(recipe))
                .filter(result -> result.status() == Status.MATCH)).as("%s 제외", excluded).isEmpty();
        }
    }

    @Test
    void linkedCartDeterminesSeaweedEvenWhenModelIsUncertainOrOmitsIt() {
        var source = sourceWithIngredients("감자1개, 김1장, 물4컵", e("감자", "감자1개"), e("김", "김1장"), e("물", "물4컵"));
        var owned = new Ingredient("감자1개", "A", IngredientState.IN_CART, "");
        var uncertainSeaweed = new Ingredient("김1장", "", IngredientState.UNCERTAIN, "");
        var uncertainPotato = new Ingredient("감자1개", "", IngredientState.UNCERTAIN, "");
        var linkedCart = List.of(new CartProduct("A", "감자/수미", "구근", "감자"));
        var linkedIntent = interpretation(List.of(linkedCart.getFirst().indexedItem()));
        for (var reported : List.of(List.of(owned, uncertainSeaweed), List.of(owned),
            List.of(uncertainPotato, uncertainSeaweed))) {
            proposed = choice(reported);
            var verified = verifyIngredients(linkedCart, List.of(), linkedIntent, List.of(source), true).orElseThrow();
            assertThat(verified.ingredients()).contains(owned,
                new Ingredient("김1장", "", IngredientState.NOT_FOUND_IN_CART, "김"),
                new Ingredient("물4컵", "", IngredientState.NOT_FOUND_IN_CART, "물"));
        }
        proposed = choice(List.of(owned, uncertainSeaweed));
        assertThat(verifyIngredients(linkedCart, List.of(), linkedIntent, List.of(source), false))
            .get().satisfies(verified -> assertThat(verified.ingredients()).contains(uncertainSeaweed));
        assertThat(verifyIngredients(linkedCart, List.of("김은 조미된 것만"), linkedIntent, List.of(source), true))
            .get().satisfies(verified -> assertThat(verified.ingredients()).contains(uncertainSeaweed));
        var excludeCorn = new RecipeInterpretation(Intent.RECOMMEND, linkedIntent.items(),
            List.of("옥수수"), List.of(), List.of(), List.of());
        assertThat(verifyIngredients(linkedCart, List.of("옥수수는 빼줘"), excludeCorn, List.of(source), true))
            .get().satisfies(verified -> assertThat(verified.ingredients()).contains(
                new Ingredient("김1장", "", IngredientState.NOT_FOUND_IN_CART, "김")));
        var seaweedAtHome = new RecipeInterpretation(Intent.RECOMMEND, linkedIntent.items(),
            List.of(), List.of("김"), List.of(), List.of());
        assertThat(verifyIngredients(linkedCart, List.of("집에 김은 있어"), seaweedAtHome, List.of(source), true))
            .get().satisfies(verified -> assertThat(verified.ingredients()).contains(
                new Ingredient("김1장", "", IngredientState.AT_HOME, "")));
        proposed = choice(List.of(owned, new Ingredient("김1장", "A", IngredientState.IN_CART, "")));
        assertThat(verifyIngredients(linkedCart, List.of(), linkedIntent, List.of(source), true)).isEmpty();
    }

    private static RecipeDocument.Evidence e(String key, String quote) {
        return new RecipeDocument.Evidence(key, quote, "INGREDIENT");
    }

    private static RecipeDocument sourceWithIngredients(String ingredients, RecipeDocument.Evidence... evidence) {
        return new RecipeDocument("R", "감자 요리", ingredients, List.of("감자를 익힌다."),
            "https://example.org/recipe", "개발용 출처", "test", "hash", 2, null, null, "ko-v2",
            java.util.Arrays.stream(evidence).map(RecipeDocument.Evidence::key).toList(), List.of(),
            List.of(evidence), List.of());
    }

    private static RecipeInterpretation interpretation(List<Item> items) {
        return new RecipeInterpretation(Intent.RECOMMEND, items, List.of(), List.of(), List.of(), List.of());
    }

    @Test
    void serverChoiceMatchesCartAndOnlyConfirmsMissingItemsWithCompleteCart() {
        var selected = new SourceSelection(Status.MATCH, "R", List.of(2), "새우젓을 넣어요.");
        var intent = new RecipeInterpretation(Intent.RECOMMEND, List.of(potato), List.of(),
            List.of("두부"), List.of("새우젓"), List.of());
        for (boolean complete : List.of(true, false)) {
            var result = RecipeChoiceValidator.fromSource(selected, intent, List.of(source),
                List.of("집에 두부도 있어. 새우젓 넣어줘."), cart, complete, IngredientAliases.EMPTY).orElseThrow();
            assertThat(result.ingredients()).contains(anchor);
            assertThat(result.ingredients()).filteredOn(i -> i.sourceText().contains("새우젓"))
                .extracting(Ingredient::state).containsExactly(complete
                    ? IngredientState.NOT_FOUND_IN_CART : IngredientState.UNCERTAIN);
        }
    }

    @Test
    void personalizedReasonUsesOneSourceSelectionAndServerIngredients() {
        var service = new RecipeAiService(gateway, "luna");
        var type = SourceSelection.class;
        var reason = "담아 둔 감자와 집에 있는 두부를 함께 끓이는 요리예요.";
        var selected = new SourceSelection(Status.MATCH, "R", List.of(1), reason);
        doReturn(Optional.of(selected)).when(gateway).callInteractive(anyString(), eq(type), eq("luna"));
        var checked = service.choose(cart, messages, interpreted, List.of(source), true).orElseThrow();
        assertThat(checked.answer()).isEqualTo(reason);
        assertThat(checked.ingredients()).contains(anchor);
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(gateway).callInteractive(prompt.capture(), eq(type), eq("luna"));
        assertThat(prompt.getValue()).contains("추천하는 이유", "감자와 두부를 끓인다.", messages.getFirst())
            .doesNotContain("구체적인 조리 방법을 인용한");
    }

    @Test
    void serverChoiceRejectsMissingReferences() {
        var invalid = new SourceSelection(Status.MATCH, "R", List.of(99), "잘못된 근거");
        assertThat(RecipeChoiceValidator.fromSource(invalid, interpreted, List.of(source), messages,
            cart, true, IngredientAliases.EMPTY)).isEmpty();
    }

    private static RecipeChoice choice(List<Ingredient> ingredients) {
        return new RecipeChoice(Status.MATCH, "R", List.of(1), "원문의 첫 단계예요.", ingredients);
    }

    private RecipeChoice proposed;

    private Optional<RecipeChoice> verifyIngredients(List<CartProduct> products, List<String> queries,
            RecipeInterpretation request, List<RecipeDocument> docs) {
        return verifyIngredients(products, queries, request, docs, false);
    }

    private Optional<RecipeChoice> verifyIngredients(List<CartProduct> products, List<String> queries,
            RecipeInterpretation request, List<RecipeDocument> docs, boolean complete) {
        return RecipeChoiceValidator.validate(proposed, request, docs, queries, products, complete,
            IngredientAliases.EMPTY);
    }

    private <T> void reply(Class<T> type, T value) {
        doReturn(Optional.of(value)).when(gateway).call(eq(LlmCallKind.INTERACTIVE), anyString(), eq(type));
    }
}
