package com.barofarm.ai.recipe.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RecipeConditionTextTest {
    @ParameterizedTest
    @CsvSource({
        "바지락이랑 애호박, 바지락, true",
        "감자 없이 못 먹어, 감자, true",
        "감자 없이 만들어 줘, 감자, true",
        "두부전이 좋아, 두부, true",
        "모시조개 없이, 모시조개, true",
        "모시조개 없이, 조개, false",
        "감자전분, 감자, false",
        "감자 전분, 감자, false",
        "김치, 김, false",
        "김치 말고 김을 넣어 줘, 김, true",
        "감자 전분 대신 감자를 넣어 줘, 감자, true"
    })
    void checksQuoteBoundariesRegardlessOfIntent(String query, String quote, boolean present) {
        assertThat(RecipeConditionText.contains(query, quote)).isEqualTo(present);
    }
}
