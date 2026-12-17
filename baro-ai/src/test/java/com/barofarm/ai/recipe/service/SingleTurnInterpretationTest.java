package com.barofarm.ai.recipe.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SingleTurnInterpretationTest {
    private final LlmGateway gateway = mock(LlmGateway.class);
    private final RecipeAiService service = new RecipeAiService(gateway, "gpt-6.1-terra");
    private final CartProduct potato = new CartProduct(UUID.randomUUID().toString(), "햇감자", "감자", "감자");

    @Test
    @DisplayName("다음 발화에 선호만 있으면 이전 요청의 제외와 보유 및 필수 조건을 지운다")
    void startsWithoutPreviousConditions() {
        var cart = List.of(potato);
        var answer = new RecipeInterpretation(Intent.RECOMMEND, List.of(),
            List.of("양파"), List.of("두부"), List.of("감자"), List.of("오븐"));
        var preference = new RecipeInterpretation(Intent.RECOMMEND, List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of(), "따뜻한 국물 요리");
        doReturn(Optional.of(answer), Optional.of(preference)).when(gateway)
            .call(eq(LlmCallKind.INTERACTIVE), anyString(), eq(RecipeInterpretation.class));

        var first = service.interpretSingle(cart, "양파 없이 감자를 꼭 쓰고 오븐은 쓰지 마. 집에 두부가 있어.").orElseThrow();
        assertThat(first.excludedIngredients()).containsExactly("양파");
        assertThat(first.homeIngredients()).containsExactly("두부");
        assertThat(first.requiredIngredients()).containsExactly("감자");
        assertThat(first.excludedTools()).containsExactly("오븐");

        assertThat(first.semanticQuery()).isEmpty();

        var next = service.interpretSingle(cart, "따뜻한 국물 요리 추천해 줘").orElseThrow();
        assertThat(next.excludedIngredients()).isEmpty();
        assertThat(next.homeIngredients()).isEmpty();
        assertThat(next.requiredIngredients()).isEmpty();
        assertThat(next.excludedTools()).isEmpty();
        assertThat(next.semanticQuery()).isEqualTo("따뜻한 국물 요리");
    }

    @Test
    @DisplayName("같은 재료를 필수 목록에 두 번 넣은 모델 응답은 거절한다")
    void rejectsDuplicateRequirements() {
        var raw = new RecipeInterpretation(Intent.RECOMMEND, List.of(), List.of(), List.of(),
            List.of("감자", "감자"), List.of());
        doReturn(Optional.of(raw)).when(gateway)
            .call(eq(LlmCallKind.INTERACTIVE), anyString(), eq(RecipeInterpretation.class));

        assertThat(service.interpretSingle(List.of(potato), "감자를 꼭 넣어 줘")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"바지락,바지락이랑 애호박", "배추,배추하고 굴", "갈치,갈치구이로 부탁해", "두부,두부전이 먹고 싶어"})
    void acceptsIngredientInDishOrConjunction(String term, String query) {
        assertThat(required(term, query)).isPresent();
    }

    @ParameterizedTest
    @CsvSource({"김,김치", "무,무침", "감자,감자전분", "감자,감자 전분", "조개,모시조개", "두부,두부전골용기", "파,파스타"})
    void rejectsPartialOrProcessedName(String term, String query) {
        assertThat(required(term, query)).isEmpty();
    }

    private Optional<RecipeInterpretation> required(String term, String query) {
        var answer = new RecipeInterpretation(Intent.RECOMMEND, List.of(), List.of(), List.of(),
            List.of(term), List.of());
        doReturn(Optional.of(answer)).when(gateway)
            .call(eq(LlmCallKind.INTERACTIVE), anyString(), eq(RecipeInterpretation.class));
        return service.interpretSingle(List.of(potato), query);
    }
}
