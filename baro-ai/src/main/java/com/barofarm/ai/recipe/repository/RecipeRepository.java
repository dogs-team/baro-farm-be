package com.barofarm.ai.recipe.repository;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.IndicesOptions;
import org.springframework.stereotype.Repository;

/** 게시된 레시피 전체에서 장바구니 재료와 겹치는 원문을 고르거나 직전 대화의 원문을 다시 읽는다. */
@Repository
@RequiredArgsConstructor
public class RecipeRepository {

    /** 한 번의 추천에서 모델에 전달할 수 있는 원문 수. */
    private static final int MAX_CANDIDATES = 3;

    private static final IndexCoordinates SEARCH = IndexCoordinates.of("recipe", RecipeDocument.USER_INDEX);
    private final ElasticsearchOperations operations;

    /** 두 색인에서 같은 필드와 정렬 규칙을 사용한다. */
    public static Map<String, Object> indexProperties() {
        var properties = new TreeMap<String, Object>();
        for (String field : List.of("recipeId", "sourceUrl", "sourceKind", "sourceHash", "normalizationVersion",
            "ingredientKeys", "stepIngredientKeys")) {
            properties.put(field, Map.of("type", "keyword"));
        }
        for (String field : List.of("title", "ingredientsText", "steps")) {
            properties.put(field, Map.of("type", "text", "analyzer", "nori"));
        }
        for (String field : List.of("ingredientEvidence", "stepIngredientEvidence")) {
            properties.put(field, Map.of("type", "object", "enabled", false));
        }
        properties.put("sourceTip", Map.of("type", "text", "index", false));
        properties.put("sourceRow", Map.of("type", "integer"));
        properties.put("servingCount", Map.of("type", "integer"));
        properties.put("sourceCredit", Map.of("type", "keyword", "index", false));
        return properties;
    }

    /** 재료를 다시 검색하지 않고 사용자가 보고 있는 레시피 한 편을 조회한다. */
    public Optional<RecipeDocument> findById(String recipeId) {
        if (recipeId == null || recipeId.isBlank()) {
            return Optional.empty();
        }
        String index = recipeId.startsWith(RecipeDocument.USER_PREFIX) ? RecipeDocument.USER_INDEX : "recipe";
        return Optional.ofNullable(operations.get(recipeId, RecipeDocument.class, IndexCoordinates.of(index)));
    }

    /** 보유 재료를 하나 이상 쓰고, 재료표와 단계에 명시된 제외 재료가 없는 원문을 찾는다. */
    public List<RecipeDocument> search(List<String> cartTerms, List<String> excludedIngredients) {
        return search(cartTerms, excludedIngredients, List.of());
    }

    /** 필수 재료가 모두 재료표에 있는 원문을 찾는다. 직전 레시피도 후보에 포함될 수 있다. */
    public List<RecipeDocument> search(List<String> cartTerms, List<String> excludedIngredients,
                                     List<String> requiredIngredients) {
        return search(cartTerms, excludedIngredients, requiredIngredients, null);
    }

    /** 다른 요리를 요청하면 직전 원문을 전체 색인에서 먼저 제외한 후 세 편을 고른다. */
    public List<RecipeDocument> search(List<String> cartTerms, List<String> excludedIngredients,
                                     List<String> requiredIngredients, String excludedRecipeId) {
        return search(cartTerms, excludedIngredients, requiredIngredients, excludedRecipeId, IngredientAliases.EMPTY);
    }

    public List<RecipeDocument> search(List<String> cartTerms, List<String> excludedIngredients,
                                     List<String> requiredIngredients, String excludedRecipeId,
                                         IngredientAliases aliases) {
        Set<String> excluded = distinctTerms(excludedIngredients);
        Set<String> ingredients = distinctTerms(cartTerms);
        ingredients.removeIf(term -> excluded.stream().anyMatch(e -> aliases.matches(term, e)));
        if (ingredients.isEmpty()) {
            return List.of();
        }

        Set<String> requiredKeys = distinctTerms(requiredIngredients);
        // 같은 재료의 여러 표기와 같은 상품의 수량은 점수에 한 번만 반영한다.
        BoolQuery.Builder matches = new BoolQuery.Builder().minimumShouldMatch("1");
        for (var names : aliases.groups(ingredients)) {
            matches.should(q -> q.constantScore(c -> c.filter(aliasQuery("ingredientKeys", names))));
        }

        // 교체할 직전 요리는 빼고, 필수 재료가 모두 재료표에 있는 후보를 남긴다.
        if (excludedRecipeId != null && !excludedRecipeId.isBlank()) {
            matches.mustNot(q -> q.term(t -> t.field("recipeId").value(excludedRecipeId)));
        }
        for (var names : aliases.groups(requiredKeys)) {
            matches.filter(aliasQuery("ingredientKeys", names));
        }

        // 제외 재료는 재료표와 조리 단계 양쪽에서 검색한다.
        for (var names : aliases.groups(excluded)) {
            matches.mustNot(aliasQuery("ingredientKeys", names));
            matches.mustNot(aliasQuery("stepIngredientKeys", names));
        }

        // 게시된 색인 전체에서 읽는다. 점수가 같은 요리는 고유 키 순서로 고정한다.
        NativeQuery query = NativeQuery.builder()
            .withQuery(matches.build()._toQuery())
            .withSort(s -> s.score(score -> score.order(SortOrder.Desc)))
            .withSort(s -> s.field(f -> f.field("recipeId").order(SortOrder.Asc)))
            .withPageable(PageRequest.of(0, MAX_CANDIDATES))
            .build();
        // 첫 등록 전에는 사용자 색인이 없어도 공공데이터만으로 검색한다.
        query.setIndicesOptions(IndicesOptions.LENIENT_EXPAND_OPEN);
        return operations.search(query, RecipeDocument.class, SEARCH).stream().map(hit -> hit.getContent()).toList();
    }

    private static Query aliasQuery(String field, List<String> names) {
        return Query.of(q -> q.terms(t -> t.field(field)
            .terms(v -> v.value(names.stream().map(FieldValue::of).toList()))));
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
