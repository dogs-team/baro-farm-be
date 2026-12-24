package com.barofarm.ai.ingredient.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.schema.IngredientExtraction;
import com.barofarm.ai.ingredient.schema.IngredientExtraction.Item;
import com.barofarm.ai.ingredient.schema.IngredientExtraction.Step;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IngredientExtractionServiceTest {
    @Test
    @DisplayName("같은 근거가 반복되면 검색어를 출처별로 중복 없이 정렬하고 원문과 단계 번호를 보존한다")
    void sortsKeysAndPreservesDistinctEvidence() {
        var onion = new Item("양파", "적양파1½개");
        var garlic = new Step("마늘", "다진 마늘", 2);
        var service = serviceReturning(
            List.of(onion, new Item("감자", "감자 2개"), onion),
            List.of(new Step("양파", "적양파", 1), garlic, garlic));

        var result = service.extract("적양파1½개, 감자 2개", List.of("적양파와 감자를 썬다.", "다진 마늘을 넣는다."));

        assertThat(result.ingredientKeys()).containsExactly("감자", "양파");
        assertThat(result.stepIngredientKeys()).containsExactly("마늘", "양파");
        assertThat(result.ingredientEvidence()).extracting(e -> e.key(), e -> e.quote())
            .containsExactlyInAnyOrder(tuple("양파", "적양파1½개"), tuple("감자", "감자 2개"));
        assertThat(result.stepIngredientEvidence()).extracting(e -> e.key(), e -> e.quote(), e -> e.stepNumber())
            .containsExactlyInAnyOrder(tuple("양파", "적양파", 1), tuple("마늘", "다진 마늘", 2));
    }

    @Test
    @DisplayName("가공품을 원재료로 잘못 분류하면 제외하고 케첩·전분·다진 마늘의 형태를 구분한다")
    void distinguishesProcessedFoodsFromPreparedIngredients() {
        var service = serviceReturning(List.of(
            new Item("토마토케첩", "토마토케첩 1큰술"),
            new Item("토마토", "토마토케첩 2큰술"),
            new Item("옥수수전분", "옥수수전분 1큰술"),
            new Item("다진 마늘", "다진 마늘 5g")), List.of());

        var result = service.extract("토마토케첩 1큰술, 토마토케첩 2큰술, 옥수수전분 1큰술, 다진 마늘 5g",
            List.of("모두 섞는다."));

        assertThat(result.ingredientKeys()).containsExactly("마늘", "옥수수전분", "토마토케첩");
        assertThat(result.ingredientEvidence()).extracting(e -> e.key(), e -> e.form())
            .containsExactlyInAnyOrder(tuple("토마토케첩", "SAUCE"), tuple("옥수수전분", "STARCH"),
                tuple("마늘", "INGREDIENT"));
    }

    @Test
    @DisplayName("가공품의 앞부분만 인용하면 재료표와 단계 양쪽에서 제외하고 조사 앞의 온전한 재료는 남긴다")
    void dropsTruncatedQuotesInBothSources() {
        var service = serviceReturning(List.of(new Item("감자", "감자"), new Item("토마토", "토마토")),
            List.of(new Step("토마토", "토마토", 1)));

        var result = service.extract("감자랑 토마토 케첩 1큰술", List.of("토마토케첩을 섞는다."));

        assertThat(result.ingredientKeys()).containsExactly("감자");
        assertThat(result.ingredientEvidence()).extracting(e -> e.quote()).containsExactly("감자");
        assertThat(result.stepIngredientKeys()).isEmpty();
        assertThat(result.stepIngredientEvidence()).isEmpty();
    }

    @Test
    @DisplayName("한 단계의 같은 인용으로 서로 다른 재료를 추출하면 거절한다")
    void rejectsConflictingStepEvidence() {
        var service = serviceReturning(List.of(new Item("감자", "감자")),
            List.of(new Step("소금", "소금", 1), new Step("설탕", "소금", 1)));

        assertThatThrownBy(() -> service.extract("감자", List.of("소금을 넣는다.")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3})
    @DisplayName("단계 번호가 범위를 벗어나거나 다른 단계를 가리키면 해당 인용을 제외한다")
    void excludesStepEvidenceFromWrongSource(int number) {
        var service = serviceReturning(List.of(new Item("토마토", "토마토 1개")),
            List.of(new Step("마늘", "다진 마늘", number)));

        var result = service.extract("토마토 1개", List.of("토마토를 으깬다.", "다진 마늘을 넣는다."));

        assertThat(result.ingredientKeys()).containsExactly("토마토");
        assertThat(result.stepIngredientKeys()).isEmpty();
        assertThat(result.stepIngredientEvidence()).isEmpty();
    }

    @Test
    @DisplayName("원문에 없는 인용이 섞이면 다른 재료가 유효해도 추출을 거절한다")
    void rejectsInventedQuote() {
        var service = serviceReturning(List.of(new Item("감자", "감자 1개"), new Item("양파", "양파 반 개")),
            List.of());

        assertThatThrownBy(() -> service.extract("감자 1개", List.of("감자를 썬다.")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("같은 재료표 인용에 서로 다른 이름을 배정하면 충돌로 거절한다")
    void rejectsConflictingKeysForOneQuote() {
        var service = serviceReturning(List.of(new Item("국간장", "국간장·소금약간씩"),
            new Item("소금", "국간장·소금약간씩")), List.of());

        assertThatThrownBy(() -> service.extract("국간장·소금약간씩", List.of("간을 맞춘다.")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("잘린 가공품을 제외한 뒤 재료표 근거가 남지 않으면 추출을 거절한다")
    void rejectsEmptyVerifiedIngredients() {
        var service = serviceReturning(List.of(new Item("옥수수", "옥수수")), List.of());

        assertThatThrownBy(() -> service.extract("옥수수전분 1큰술", List.of("물에 푼다.")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("감자 전분 뒤에 감자가 따로 있으면 두 번째 문구로 감자를 인정한다")
    void acceptsStandaloneIngredientAfterProcessedFood() {
        var service = serviceReturning(List.of(new Item("감자", "감자")), List.of());

        var result = service.extract("감자 전분 1큰술, 감자 1개", List.of());

        assertThat(result.ingredientKeys()).containsExactly("감자");
    }

    @Test
    @DisplayName("감자탕과 감자 전분에서 잘라 낸 감자는 제외하고 따로 적힌 감자는 남긴다")
    void checksEndingAndFormAtTheSameOccurrence() {
        var service = serviceReturning(List.of(new Item("감자", "감자"), new Item("소금", "소금")), List.of());

        assertThat(service.extract("감자탕, 감자 전분, 소금", List.of()).ingredientKeys()).containsExactly("소금");
        assertThat(service.extract("감자 전분, 감자, 소금", List.of()).ingredientKeys()).containsExactly("감자", "소금");
    }

    private static IngredientExtractionService serviceReturning(List<Item> ingredients, List<Step> steps) {
        var model = mock(LlmGateway.class);
        when(model.call(any(), anyString(), eq(IngredientExtraction.class)))
            .thenReturn(Optional.of(new IngredientExtraction(ingredients, steps)));
        return new IngredientExtractionService(model);
    }
}
