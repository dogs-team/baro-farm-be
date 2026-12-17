package com.barofarm.ai.recipe.repository;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.CombinedFieldsQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.ConstantScoreQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.TermsQuery;
import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.FetchSourceFilter;
import org.springframework.stereotype.Repository;

/** 장바구니 재료와 사용자의 선호를 반영해 추천 후보를 최대 세 편 찾는다. */
@Repository
@RequiredArgsConstructor
public class RecipeRepository {

    /** 한 번의 추천에서 모델에 전달할 수 있는 원문 수. */
    private static final int MAX_CANDIDATES = 3;
    /** 재료 순위에서 4위인 요리도 선호 순위가 높으면 뽑힐 수 있어 두 목록을 각각 최대 1,000편까지 비교한다. */
    private static final int RANK_WINDOW_SIZE = 1_000;
    /** 순위에 60을 더하면 1위가 1/61점, 2위가 1/62점이 되어 상위권의 점수 차이가 작아진다. */
    private static final int RRF_RANK_CONSTANT = 60;

    private static final IndexCoordinates SEARCH = IndexCoordinates.of("recipe");
    private final ElasticsearchOperations operations;

    /** 공공 레시피를 게시할 때 검색할 필드와 원문 그대로 보관할 필드를 정한다. */
    public static Map<String, Object> indexProperties() {
        var properties = new TreeMap<String, Object>();
        // 재료명은 통째로 비교한다. '감자'를 찾을 때 '감자전분'까지 일치하지 않도록 keyword로 저장한다.
        for (String field : List.of("recipeId", "sourceUrl", "sourceKind", "sourceHash", "normalizationVersion",
            "ingredientKeys", "stepIngredientKeys")) {
            properties.put(field, Map.of("type", "keyword"));
        }
        // 요리 설명에서는 '감자를 썬다'도 '감자'로 찾고 싶다. 한국어 분석기 Nori가 '감자'와 조사 '를'을 나눠 준다.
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

    public List<RecipeDocument> search(List<String> priority, List<String> excluded) {
        return search(priority, excluded, List.of());
    }

    public List<RecipeDocument> search(List<String> priority, List<String> excluded, List<String> required) {
        return searchPublic(priority, excluded, required, IngredientAliases.EMPTY);
    }

    public List<RecipeDocument> searchPublic(List<String> cartTerms, List<String> excludedIngredients,
                                              List<String> requiredIngredients, IngredientAliases aliases) {
        return searchPublic(cartTerms, excludedIngredients, requiredIngredients, aliases, "");
    }

    /**
     * 장바구니 재료가 하나 이상 겹치고 필수 재료를 모두 포함하며 제외 재료를 쓰지 않는 원문을 찾는다.
     *
     * @param cartTerms 장바구니에서 식별한 재료명
     * @param excludedIngredients 재료표나 조리 단계에 나오면 제외할 재료명
     * @param requiredIngredients 재료표에 반드시 있어야 하는 재료명
     * @param aliases 이번 요청에서 같은 재료로 취급할 이름을 묶은 사전
     * @param preference '얼큰한 국물'처럼 사용자가 원하는 요리를 설명한 문구. 없으면 장바구니 재료가 많이 겹치는 순으로 찾는다.
     * @return 검색 순서대로 최대 세 편. 사용할 장바구니 재료나 일치하는 원문이 없으면 빈 목록
     */
    public List<RecipeDocument> searchPublic(List<String> cartTerms, List<String> excludedIngredients,
            List<String> requiredIngredients, IngredientAliases aliases, String preference) {
        Set<String> excluded = distinctTerms(excludedIngredients);
        Set<String> available = usableCartTerms(cartTerms, excluded, aliases);
        if (available.isEmpty()) {
            return List.of();
        }

        Query ingredients = ingredientQuery(available, distinctTerms(requiredIngredients), excluded, aliases);
        if (preference == null || preference.isBlank()) {
            return documents(ingredients);
        }

        // 재료와 선호 문구로 각각 순위를 매길 때는 레시피 ID만 비교하고 최종 후보의 본문만 가져온다.
        List<String> ingredientRanking = rankedIds(ingredients);
        if (ingredientRanking.isEmpty()) {
            return List.of();
        }
        Query preferred = preferenceQuery(ingredients, preference.strip());
        List<String> preferenceRanking = rankedIds(preferred);
        List<String> selectedIds = fuse(ingredientRanking, preferenceRanking);
        return selectedDocuments(ingredients, selectedIds);
    }

    /** 사전에 계란과 달걀이 같은 재료로 등록돼 있다면 '달걀은 빼 줘'라는 요청에 장바구니의 계란도 빼고 검색한다. */
    private static Set<String> usableCartTerms(List<String> cartTerms, Set<String> excluded,
            IngredientAliases aliases) {
        Set<String> available = distinctTerms(cartTerms);
        for (String name : excluded) {
            available.removeIf(term -> aliases.matches(term, name));
        }
        return available;
    }

    /** 장바구니에서 쓸 수 있는 재료가 한 종류 늘어날 때마다 레시피 점수도 1점씩 높아진다. */
    private static Query ingredientQuery(Set<String> available, Set<String> required, Set<String> excluded,
            IngredientAliases aliases) {
        BoolQuery.Builder conditions = new BoolQuery.Builder();

        // 필수 재료를 모두 갖춘 요리라도 장바구니 재료를 하나도 쓰지 않으면 제외한다.
        conditions.minimumShouldMatch("1");

        // 계란과 달걀이 같은 재료라면 재료표에 두 이름이 다 있어도 장바구니의 계란 한 종류만 쓴 셈이다.
        for (List<String> ingredientNames : aliases.groups(available)) {
            Query matchesIngredient = matchesAny("ingredientKeys", ingredientNames);
            Query onePointPerIngredient = new ConstantScoreQuery.Builder()
                .filter(matchesIngredient)
                .build()._toQuery();
            conditions.should(onePointPerIngredient);
        }

        // 필수 재료는 포함 여부만 확인한다. 장바구니에도 있는 재료에 점수를 두 번 주지 않는다.
        for (List<String> names : aliases.groups(required)) {
            conditions.filter(matchesAny("ingredientKeys", names));
        }

        // 재료표에서 빠졌더라도 조리 단계에 제외 재료가 나오면 그 요리를 거른다.
        for (List<String> names : aliases.groups(excluded)) {
            conditions.mustNot(matchesAny("ingredientKeys", names));
            conditions.mustNot(matchesAny("stepIngredientKeys", names));
        }
        return conditions.build()._toQuery();
    }

    /** 재료 조건을 통과한 요리 중 제목, 재료표, 조리 단계가 사용자의 선호 문구와 잘 맞는 순서로 찾는다. */
    private static Query preferenceQuery(Query ingredients, String preference) {
        Query text = new CombinedFieldsQuery.Builder()
            .fields("title", "ingredientsText", "steps")
            .query(preference)
            .build()._toQuery();
        return new BoolQuery.Builder().filter(ingredients).must(text).build()._toQuery();
    }

    /** 검색 서버가 본문을 돌려주는 순서가 달라질 수 있어 앞에서 정한 순위대로 다시 정렬한다. */
    private List<RecipeDocument> selectedDocuments(Query ingredients, List<String> selectedIds) {
        Query selected = new BoolQuery.Builder()
            .filter(ingredients)
            .filter(matchesAny("recipeId", selectedIds))
            .build()._toQuery();
        List<RecipeDocument> recipes = documents(selected);
        Comparator<RecipeDocument> byRank = Comparator.comparingInt(recipe -> selectedIds.indexOf(recipe.recipeId()));
        return recipes.stream().sorted(byRank).toList();
    }

    /** 재료 수와 문구 일치 점수의 단위가 달라 각 목록에서 1/(60 + 등수)를 더한다. 재료 순위에 든 요리만 남긴다. */
    static List<String> fuse(List<String> ingredientRanking, List<String> preferenceRanking) {
        Map<String, Double> scoreByRecipeId = new HashMap<>();
        addRankScores(ingredientRanking, scoreByRecipeId);
        addRankScores(preferenceRanking, scoreByRecipeId);
        // 합산 점수가 같으면 장바구니 재료가 많이 겹친 순서를 따른다.
        Comparator<String> byScore = Comparator.comparingDouble(scoreByRecipeId::get);
        return ingredientRanking.stream()
            .sorted(byScore.reversed())
            .limit(MAX_CANDIDATES)
            .toList();
    }

    private static void addRankScores(List<String> ranking, Map<String, Double> scoreByRecipeId) {
        int rank = 1;
        for (String recipeId : ranking) {
            double points = 1.0 / (RRF_RANK_CONSTANT + rank);
            double previousScore = scoreByRecipeId.getOrDefault(recipeId, 0.0);
            scoreByRecipeId.put(recipeId, previousScore + points);
            rank++;
        }
    }

    /** 순위 비교에는 ID만 쓰지만 검색 결과를 RecipeDocument로 읽으려면 원문 행 번호도 필요하다. */
    private List<String> rankedIds(Query condition) {
        String[] fields = {"recipeId", "sourceRow"};
        NativeQuery query = sortedSearch(condition, RANK_WINDOW_SIZE)
            .withSourceFilter(FetchSourceFilter.of(fields, null))
            .build();
        return operations.search(query, RecipeDocument.class, SEARCH).stream()
            .map(hit -> hit.getContent().recipeId()).toList();
    }

    private List<RecipeDocument> documents(Query condition) {
        NativeQuery query = sortedSearch(condition, MAX_CANDIDATES).build();
        return operations.search(query, RecipeDocument.class, SEARCH).stream()
            .map(hit -> hit.getContent()).toList();
    }

    /** 점수가 같을 때도 매번 같은 순서로 조회하도록 원문 ID가 앞선 요리를 먼저 받는다. */
    private static NativeQueryBuilder sortedSearch(Query condition, int limit) {
        return NativeQuery.builder()
            .withQuery(condition)
            .withSort(sort -> sort.score(score -> score.order(SortOrder.Desc)))
            .withSort(sort -> sort.field(field -> field.field("recipeId").order(SortOrder.Asc)))
            .withPageable(PageRequest.of(0, limit));
    }

    /** 목록에 있는 값 중 하나라도 지정한 필드의 값과 정확히 일치하는지 확인한다. */
    private static Query matchesAny(String field, List<String> values) {
        List<FieldValue> terms = values.stream().map(FieldValue::of).toList();
        return new TermsQuery.Builder().field(field).terms(query -> query.value(terms)).build()._toQuery();
    }

    private static Set<String> distinctTerms(List<String> terms) {
        Set<String> result = new LinkedHashSet<>();
        if (terms == null) {
            return result;
        }
        for (String term : terms) {
            if (term != null && !term.isBlank()) {
                result.add(term.strip());
            }
        }
        return result;
    }
}
