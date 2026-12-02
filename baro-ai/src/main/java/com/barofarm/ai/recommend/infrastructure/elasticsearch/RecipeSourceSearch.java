package com.barofarm.ai.recommend.infrastructure.elasticsearch;

import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType;
import com.barofarm.ai.recommend.domain.RecipeIngredientMatch;
import com.barofarm.ai.recommend.domain.RecipeSource;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.stereotype.Repository;

/** 게시된 레시피 전체에서 장바구니 재료와 겹치는 원문을 고르거나 직전 대화의 원문을 다시 읽는다. */
@Repository
@RequiredArgsConstructor
public class RecipeSourceSearch {

    /** 한 번의 추천에서 모델에 전달할 수 있는 원문 수. */
    private static final int MAX_CANDIDATES = 3;

    private static final int SEARCH_PAGE_SIZE = 24;

    /** 수집기가 게시한 현재 레시피 별칭에서 원문을 읽는다. */
    private final ElasticsearchOperations operations;

    /** 재료를 다시 검색하지 않고 사용자가 보고 있는 레시피 한 편을 조회한다. */
    public Optional<RecipeSource> findById(String recipeId) {
        if (recipeId == null || recipeId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(operations.get(recipeId, RecipeSource.class));
    }

    /** 보유 재료를 하나 이상 쓰고, 재료표와 단계에 명시된 제외 재료가 없는 원문을 찾는다. */
    public List<RecipeSource> search(List<String> cartTerms, List<String> excludedIngredients) {
        return search(cartTerms, excludedIngredients, List.of());
    }

    /** 필수 재료가 모두 재료표에 있는 원문을 찾는다. 직전 레시피도 후보에 포함될 수 있다. */
    public List<RecipeSource> search(List<String> cartTerms, List<String> excludedIngredients,
                                     List<String> requiredIngredients) {
        return search(cartTerms, excludedIngredients, requiredIngredients, null);
    }

    /** 다른 요리를 요청하면 직전 원문을 전체 색인에서 먼저 제외한 후 세 편을 고른다. */
    public List<RecipeSource> search(List<String> cartTerms, List<String> excludedIngredients,
                                     List<String> requiredIngredients, String excludedRecipeId) {
        // 1. 보유 검색어를 정리한다. 같은 상품을 여러 번 담아도 재료 하나로 센다.
        Set<String> excluded = distinctTerms(excludedIngredients);
        Set<String> ingredients = distinctTerms(cartTerms);
        ingredients.removeAll(excluded);
        if (ingredients.isEmpty()) {
            return List.of();
        }

        // 2. 재료표에서 일치한 재료마다 1점을 준다. 제목에만 있는 재료나 같은 재료의 반복은 점수를 더하지 않는다.
        BoolQuery.Builder matches = new BoolQuery.Builder().minimumShouldMatch("1");
        for (String ingredient : ingredients) {
            matches.should(q -> q.constantScore(c -> c.filter(f -> f.matchPhrase(m -> m
                .field("ingredientsText").query(ingredient)))));
        }

        // 3. 교체할 직전 요리는 빼고, 필수 재료가 모두 재료표에 있는 후보를 남긴다.
        if (excludedRecipeId != null && !excludedRecipeId.isBlank()) {
            matches.mustNot(q -> q.term(t -> t.field("recipeId").value(excludedRecipeId)));
        }
        for (String required : distinctTerms(requiredIngredients)) {
            matches.filter(q -> q.matchPhrase(m -> m.field("ingredientsText").query(required)));
        }

        // 4. 재료표와 조리 단계에서 제외한다. 재료표에 빠졌어도 단계에서 양파를 쓰는 요리는 후보에서 뺀다.
        for (String ingredient : excluded) {
            matches.mustNot(q -> q.multiMatch(m -> m.fields("ingredientsText", "steps")
                .type(TextQueryType.Phrase).query(ingredient)));
        }

        // 5. 게시된 색인 전체에서 읽는다. 점수가 같은 요리는 고유 키 순서로 고정한다.
        NativeQuery query = NativeQuery.builder()
            .withQuery(matches.build()._toQuery())
            .withSort(s -> s.score(score -> score.order(SortOrder.Desc)))
            .withSort(s -> s.field(f -> f.field("recipeId").order(SortOrder.Asc)))
            .withPageable(PageRequest.of(0, SEARCH_PAGE_SIZE))
            .build();
        // 형태소가 겹쳐도 재료 자체는 다를 수 있다. 검증 가능한 원문을 세 편 모을 때까지 다음 순위를 읽는다.
        List<RecipeSource> candidates = new ArrayList<>(MAX_CANDIDATES);
        while (true) {
            var page = operations.search(query, RecipeSource.class).getSearchHits();
            for (var hit : page) {
                var source = hit.getContent();
                if (ingredients.stream()
                    .anyMatch(term -> RecipeIngredientMatch.contains(source.ingredientsText(), term))) {
                    candidates.add(source);
                    if (candidates.size() == MAX_CANDIDATES) {
                        return candidates;
                    }
                }
            }
            if (page.size() < SEARCH_PAGE_SIZE) {
                return candidates;
            }
            query.setSearchAfter(page.getLast().getSortValues());
        }
    }

    /** 빈 항목과 앞뒤 공백을 제거하고, 같은 재료가 여러 번 나오면 처음 등장한 순서로 한 번만 남긴다. */
    private static Set<String> distinctTerms(List<String> terms) {
        Set<String> result = new LinkedHashSet<>();
        if (terms != null) {
            for (String term : terms) {
                if (term != null && !term.isBlank()) {
                    result.add(term.strip());
                }
            }
        }
        return result;
    }
}
