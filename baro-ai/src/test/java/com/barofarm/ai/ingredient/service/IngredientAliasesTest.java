package com.barofarm.ai.ingredient.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.barofarm.ai.ingredient.service.IngredientAliases.ProductProof;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 사전을 게시할 때 선택한 정책에 따라 같은 상품의 판정이 달라지는 경우를 확인한다. */
class IngredientAliasesTest {

    private static final List<List<String>> GROUPS = List.of(List.of("달걀", "계란"));

    @Test
    @DisplayName("사전 형식 3부터는 상품별 보류 기록이 있어도 계란과 달걀을 같은 재료로 인정한다")
    void usesNamesInsteadOfPreviousProductDecisions() {
        var aliases = IngredientAliases.published(1, 3, GROUPS, Set.of("egg"), Map.of());

        assertThat(aliases.productConfirmed("계란", "egg", "달걀", null)).isTrue();
        assertThat(aliases.productConfirmed("감자", "egg", "달걀", null)).isFalse();
    }

    @Test
    @DisplayName("사전 형식 2에서는 재료명이 같아도 판정을 보류한 상품을 제외한다")
    void deferralOverridesExactName() {
        var aliases = IngredientAliases.published(5, 2, GROUPS, Set.of("held"), Map.of());

        assertThat(aliases.productConfirmed("계란", "held", "계란", null)).isFalse();
        assertThat(aliases.productConfirmed("계란", "other", "계란", null)).isTrue();
    }

    @Test
    @DisplayName("사전 형식 2에서 상품명이 달걀 10개에서 달걀 30개로 바뀌면 계란 대신 쓸 수 없다")
    void requiresUnchangedEvidenceForAlias() {
        var approved = new ProductProof("달걀", "달걀 10개", "달걀·알류", "달걀", "INGREDIENT");
        var changed = new ProductProof("달걀", "달걀 30개", "달걀·알류", "달걀", "INGREDIENT");
        var aliases = IngredientAliases.published(5, 2, GROUPS, Set.of(), Map.of("egg", approved));

        assertThat(aliases.productConfirmed("계란", "egg", "달걀", approved)).isTrue();
        assertThat(aliases.productConfirmed("계란", "egg", "달걀", changed)).isFalse();
        assertThat(aliases.productConfirmed("계란", "egg", "달걀", null)).isFalse();
        assertThat(aliases.productConfirmed("계란", "egg", "감자", approved)).isFalse();
    }

    @Test
    @DisplayName("별칭은 정렬해 한 번만 반환하고 미등록 재료는 처음 요청한 위치에 남긴다")
    void keepsFirstGroupOrder() {
        var aliases = new IngredientAliases(1, GROUPS);

        assertThat(aliases.groups(List.of("감자", "달걀", "계란", "감자")))
            .containsExactly(List.of("감자"), List.of("계란", "달걀"));
        assertThat(aliases.names(null)).isEmpty();
        assertThat(aliases.matches("감자", null)).isFalse();
    }

    @Test
    @DisplayName("한 재료명이 여러 별칭 묶음에 속하면 사전을 만들 수 없다")
    void rejectsOverlappingGroups() {
        var groups = List.of(List.of("달걀", "계란"), List.of("계란", "계란말이"));

        assertThatThrownBy(() -> new IngredientAliases(1, groups))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Invalid or overlapping ingredient name");
    }
}
