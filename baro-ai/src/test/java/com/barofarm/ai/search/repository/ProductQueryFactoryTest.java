package com.barofarm.ai.search.repository;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch._types.FieldValue;
import com.barofarm.ai.search.dto.ProductSearchRequest;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

/** Elasticsearch에 전달하는 필수 조건과 순위에만 영향을 주는 조건을 구분해 확인한다. */
class ProductQueryFactoryTest {

    private static final PageRequest FIRST_PAGE = PageRequest.of(0, 10);

    @Test
    @DisplayName("재료명이 공백이면 판매 중인 상품도 구매 후보에서 제외한다")
    void blankIngredientMatchesNothing() {
        var query = ProductQueryFactory.purchaseCandidates("  ", FIRST_PAGE).getQuery().bool();

        assertThat(query.must()).anyMatch(condition -> condition.isMatchNone());
        assertThat(query.should()).isEmpty();
    }

    @Test
    @DisplayName("재료 하나는 대표 이름으로 거르고 입력한 문구가 판매명에 있으면 점수를 더한다")
    void singleIngredientUsesNormalizedFilterAndOriginalPhrase() {
        var query = ProductQueryFactory.purchaseCandidates(List.of("케첩"), FIRST_PAGE).getQuery().bool();

        var ingredient = query.filter().getFirst().term();
        assertThat(ingredient.field()).isEqualTo("normalizedIngredientName");
        assertThat(ingredient.value().stringValue()).isEqualTo("토마토케첩");
        assertThat(query.should().getFirst().matchPhrase().query()).isEqualTo("케첩");
        assertThat(query.minimumShouldMatch()).isNull();
    }

    @Test
    @DisplayName("별칭은 사전의 표기대로 검색하고 판매명에 별칭이 없어도 구매 후보로 남긴다")
    void aliasesRemainDistinctAndPhrasesAreOptional() {
        var names = List.of("케첩", "토마토케첩");
        var query = ProductQueryFactory.purchaseCandidates(names, FIRST_PAGE).getQuery().bool();

        var ingredients = query.filter().getFirst().terms();
        assertThat(ingredients.field()).isEqualTo("normalizedIngredientName");
        assertThat(ingredients.terms().value()).extracting(FieldValue::stringValue).containsExactlyElementsOf(names);
        assertThat(query.should()).extracting(match -> match.matchPhrase().query()).containsExactlyElementsOf(names);
        assertThat(query.minimumShouldMatch()).isNull();
    }

    @Test
    @DisplayName("일반 검색은 판매명 조건이 하나 이상 맞아야 하며 오타 일치에 가장 낮은 가중치를 둔다")
    void keywordRequiresAtLeastOneNameMatch() {
        var request = new ProductSearchRequest("감자", null, null, null);
        var query = ProductQueryFactory.buildSearchQuery(request, FIRST_PAGE).getQuery().bool();

        assertThat(query.minimumShouldMatch()).isEqualTo("1");
        assertThat(query.should()).hasSize(3);
        assertThat(query.should().get(0).matchPhrase().boost()).isEqualTo(2.0f);
        assertThat(query.should().get(1).match().boost()).isEqualTo(1.0f);
        var fuzzy = query.should().get(2).match();
        assertThat(fuzzy.field()).isEqualTo("productName.word");
        assertThat(fuzzy.fuzziness()).isEqualTo("1");
        assertThat(fuzzy.prefixLength()).isEqualTo(1);
        assertThat(fuzzy.boost()).isEqualTo(0.3f);
    }

    @Test
    @DisplayName("한 글자 검색어는 오타 일치 조건을 추가하지 않는다")
    void singleCharacterSkipsFuzzyMatch() {
        var request = new ProductSearchRequest("감", null, null, null);
        var query = ProductQueryFactory.buildSearchQuery(request, FIRST_PAGE).getQuery().bool();

        assertThat(query.should()).hasSize(2);
        assertThat(query.should().get(0).isMatchPhrase()).isTrue();
        assertThat(query.should().get(1).match().fuzziness()).isNull();
    }
}
