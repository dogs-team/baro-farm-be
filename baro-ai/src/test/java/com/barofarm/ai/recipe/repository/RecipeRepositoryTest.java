package com.barofarm.ai.recipe.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;

class RecipeRepositoryTest {
    private static final IndexCoordinates RECIPES = IndexCoordinates.of("recipe");
    private static final IngredientAliases ALIASES = new IngredientAliases(1, List.of(List.of("계란", "달걀")));
    private final ElasticsearchOperations operations = mock(ElasticsearchOperations.class);
    private final RecipeRepository repository = new RecipeRepository(operations);

    @Test
    @DisplayName("제외한 달걀과 같은 그룹인 계란만 남으면 선호 구절이 있어도 검색하지 않는다")
    void skipsSearchWhenAllCartGroupsAreExcluded() {
        var result = repository.searchPublic(List.of(" 계란 ", "계란"), List.of("달걀"), List.of(), ALIASES, "국물");

        assertThat(result).isEmpty();
        verifyNoInteractions(operations);
    }

    @Test
    @DisplayName("선호 구절이 공백이면 재료 순위로 본문 세 편만 요청한다")
    void blankPreferenceReadsDocumentsOnce() {
        var documents = hits("a", "b");
        when(operations.search(any(NativeQuery.class), eq(RecipeDocument.class), eq(RECIPES)))
            .thenReturn(documents);

        var result = repository.searchPublic(List.of("감자"), List.of(), List.of(), ALIASES, "  ");

        assertThat(result).extracting(RecipeDocument::recipeId).containsExactly("a", "b");
        var query = requests(1).getFirst();
        assertThat(query.getPageable().getPageSize()).isEqualTo(3);
        assertThat(query.getSourceFilter()).isNull();
    }

    @Test
    @DisplayName("재료 조건에 맞는 원문이 없으면 선호 검색과 본문 조회를 생략한다")
    void stopsAfterEmptyIngredientRanking() {
        var emptyRanking = hits();
        when(operations.search(any(NativeQuery.class), eq(RecipeDocument.class), eq(RECIPES)))
            .thenReturn(emptyRanking);

        var result = repository.searchPublic(List.of("감자"), List.of(), List.of(), ALIASES, "국물");

        assertThat(result).isEmpty();
        assertThat(requests(1).getFirst().getPageable().getPageSize()).isEqualTo(1_000);
    }

    @Test
    @DisplayName("재료 순위 4위도 선호 순위로 올라올 수 있고 본문을 다시 읽어도 결합 순위를 유지한다")
    void restoresCombinedOrderAfterReadingDocuments() {
        var ingredientRanking = hits("a", "b", "c", "d");
        var preferenceRanking = hits("d");
        var documents = hits("a", "b", "d");
        when(operations.search(any(NativeQuery.class), eq(RecipeDocument.class), eq(RECIPES)))
            .thenReturn(ingredientRanking).thenReturn(preferenceRanking).thenReturn(documents);

        var result = repository.searchPublic(List.of("감자"), List.of(), List.of(), ALIASES, " 국물 ");

        assertThat(result).extracting(RecipeDocument::recipeId).containsExactly("d", "a", "b");
        var queries = requests(3);
        assertThat(queries).extracting(query -> query.getPageable().getPageSize()).containsExactly(1_000, 1_000, 3);
        for (NativeQuery ranking : queries.subList(0, 2)) {
            assertThat(ranking.getSourceFilter().getIncludes()).containsExactly("recipeId", "sourceRow");
        }
        assertThat(queries.getLast().getSourceFilter()).isNull();
    }

    private List<NativeQuery> requests(int count) {
        var queries = ArgumentCaptor.forClass(NativeQuery.class);
        verify(operations, times(count)).search(queries.capture(), eq(RecipeDocument.class), eq(RECIPES));
        return queries.getAllValues();
    }

    /** 외부 검색 결과의 ID와 순서만 정한다. 실제 색인에서 재료 조건을 거르는 동작은 RecipeCartIntegrationTest에서 확인한다. */
    @SuppressWarnings("unchecked")
    private static SearchHits<RecipeDocument> hits(String... ids) {
        List<SearchHit<RecipeDocument>> rows = new ArrayList<>();
        for (String id : ids) {
            RecipeDocument recipe = mock(RecipeDocument.class);
            when(recipe.recipeId()).thenReturn(id);
            SearchHit<RecipeDocument> hit = mock(SearchHit.class);
            when(hit.getContent()).thenReturn(recipe);
            rows.add(hit);
        }
        SearchHits<RecipeDocument> result = mock(SearchHits.class);
        when(result.stream()).thenAnswer(call -> rows.stream());
        return result;
    }
}
