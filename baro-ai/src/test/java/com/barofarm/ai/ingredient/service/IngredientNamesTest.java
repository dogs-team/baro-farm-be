package com.barofarm.ai.ingredient.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 상품명에서 손질 표현은 생략해도 전분이나 소스 같은 가공품은 원재료와 구분하는지 확인한다. */
class IngredientNamesTest {

    @Test
    @DisplayName("손질 표현은 뒤에 이름이 남을 때만 한 번 제거한다")
    void stripsOnlyOnePreparationPrefix() {
        assertThat(IngredientNames.name("  채 썬 양파  ")).isEqualTo("양파");
        assertThat(IngredientNames.name("손질한 다진 마늘")).isEqualTo("다진 마늘");
        assertThat(IngredientNames.name("다진")).isEqualTo("다진");
    }

    @Test
    @DisplayName("재료명이 없으면 빈 문자열을 반환한다")
    void returnsEmptyNameForNull() {
        assertThat(IngredientNames.name(null)).isEmpty();
    }

    @Test
    @DisplayName("케첩과 토마토 케찹을 한 이름으로 통일한다")
    void normalizesAliases() {
        assertThat(IngredientNames.name("토마토 케찹")).isEqualTo("토마토케첩");
        assertThat(IngredientNames.name("케첩")).isEqualTo("토마토케첩");
    }

    @Test
    @DisplayName("판매명에 분말이 먼저 나와도 전분이 함께 있으면 전분으로 판정한다")
    void followsConfiguredFormPriority() {
        assertThat(IngredientNames.form("분말 감자전분")).isEqualTo("STARCH");
    }

    @Test
    @DisplayName("재료명 바로 뒤에서 시작하는 가공 형태만 해당 재료에 붙은 것으로 본다")
    void checksOnlyTheBeginningOfTheSuffix() {
        assertThat(IngredientNames.startsWithFormLabel("전분을 넣어")).isTrue();
        assertThat(IngredientNames.startsWithFormLabel("와 전분을 넣어")).isFalse();
    }

    @Test
    @DisplayName("매대가 가공 형태를 지정하면 판매명보다 그 형태를 우선한다")
    void categoryOverridesProductName() {
        assertThat(IngredientNames.accepts("참치통조림", "참치 소스", "통조림")).isTrue();
        assertThat(IngredientNames.accepts("참치 소스", "참치 소스", "통조림")).isFalse();
    }

    @Test
    @DisplayName("매대에서 형태를 알 수 없으면 판매명에 나온 가공 형태를 유지해야 한다")
    void fallsBackToProductName() {
        assertThat(IngredientNames.accepts("감자", "감자전분", "")).isFalse();
        assertThat(IngredientNames.accepts("감자전분", "감자녹말", "")).isTrue();
        assertThat(IngredientNames.accepts("감자", "감자", "")).isTrue();
    }
}
