package com.barofarm.ai.search.repository;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.KnnQuery;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Operator;
import co.elastic.clients.json.JsonData;
import com.barofarm.ai.ingredient.service.IngredientNames;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSearchRequest;
import java.util.List;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.query.FetchSourceFilter;

/** 상품 검색어 가중치, 필터와 정렬을 Elasticsearch 질의로 조립한다. */
public final class ProductQueryFactory {

    /** 키워드 검색과 벡터 검색에서 각각 순위 합산에 사용할 상품 수. */
    static final int WINDOW = 50;
    static final String SHARD_PREFERENCE = "baro-product-search";

    private static final int MIN_FUZZY_KEYWORD_LENGTH = 2;
    static final String[] EXCLUDED_SOURCE_FIELDS = {"vector"};
    static final String[] AUTOCOMPLETE_SOURCE_FIELDS = {"productId", "productName"};

    private ProductQueryFactory() {
    }

    /** 재료명 하나를 받으면 표기를 통일한 이름으로 구매 후보를 찾는다. */
    public static NativeQuery purchaseCandidates(String term, Pageable pageable) {
        if (term == null || term.isBlank()) {
            return purchaseCandidates(List.of(), pageable);
        }
        return purchaseCandidates(List.of(IngredientNames.name(term)), pageable);
    }

    /** 재료명이나 그 별칭에 해당하는 상품만 고른다. 판매명에 해당 문구가 있으면 순위를 높인다. */
    public static NativeQuery purchaseCandidates(List<String> names, Pageable pageable) {
        var query = new BoolQuery.Builder();
        applyIngredientFilter(query, names);
        for (String name : names) {
            query.should(match -> match.matchPhrase(phrase -> phrase.field("productName").query(name)));
        }

        query.filter(filter -> filter.exists(field -> field.field("productId")));
        applyPriceFilter(query, 0L, null);
        return rankedProducts(query, null, pageable);
    }

    private static void applyIngredientFilter(BoolQuery.Builder query, List<String> names) {
        if (names.isEmpty()) {
            // 재료 조건을 생략하면 무관한 판매 상품까지 후보가 된다.
            query.must(condition -> condition.matchNone(none -> none));
            return;
        }
        if (names.size() == 1) {
            String normalizedName = IngredientNames.name(names.getFirst());
            query.filter(filter -> filter.term(term -> term.field("normalizedIngredientName").value(normalizedName)));
            return;
        }

        // 여러 이름은 사전에 등록된 표기를 그대로 비교한다.
        var aliases = names.stream().map(FieldValue::of).toList();
        query.filter(filter -> filter.terms(terms -> terms.field("normalizedIngredientName")
            .terms(values -> values.value(aliases))));
    }

    /** 검색어가 비어 있으면 판매 상태와 요청한 카테고리, 가격만으로 검색한다. */
    public static NativeQuery buildSearchQuery(ProductSearchRequest request, Pageable pageable) {
        var query = new BoolQuery.Builder();
        applyCategoryFilter(query, request.categoryCodes());
        applyPriceFilter(query, request.priceMin(), request.priceMax());
        return rankedProducts(query, request.keyword(), pageable);
    }

    /** 지정한 도매 자료에서 수집한 상품 중 검색어와 의미가 가까운 상품을 찾는다. */
    static NativeQuery vectorCandidates(ProductSearchRequest request, List<Float> vector, String sourceHash) {
        var filter = new BoolQuery.Builder();
        applyStatusFilter(filter);
        applyCategoryFilter(filter, request.categoryCodes());
        applyPriceFilter(filter, request.priceMin(), request.priceMax());
        filter.filter(f -> f.term(t -> t.field("sourceHash").value(sourceHash)));
        return NativeQuery.builder()
            .withKnnQuery(KnnQuery.of(k -> k.field("vector").queryVector(vector).numCandidates(200L)
                .filter(f -> f.bool(filter.build()))))
            .withPreference(SHARD_PREFERENCE)
            .withPageable(PageRequest.of(0, WINDOW))
            .withSourceFilter(FetchSourceFilter.of(null, EXCLUDED_SOURCE_FIELDS))
            .build();
    }

    /** 상품명이 검색어와 일치하는 정도가 같으면 색인 문서의 갱신 시각이 더 최근인 상품을 앞에 둔다. */
    private static NativeQuery rankedProducts(BoolQuery.Builder query, String keyword, Pageable pageable) {
        applyStatusFilter(query);
        if (keyword != null && !keyword.isBlank()) {
            applyKeywordShouldClauses(query, keyword);
            // 이름 조건을 하나도 만족하지 못한 상품이 필터만 통과해 검색되는 것을 막는다.
            query.minimumShouldMatch("1");
        }
        return NativeQuery.builder()
            .withQuery(query.build()._toQuery())
            .withSort(sort -> sort.score(score -> score.order(SortOrder.Desc)))
            .withSort(sort -> sort.field(field -> field.field("updatedAt").order(SortOrder.Desc)))
            .withSourceFilter(FetchSourceFilter.of(null, EXCLUDED_SOURCE_FIELDS))
            .withPageable(pageable)
            .build();
    }

    static void applyKeywordShouldClauses(BoolQuery.Builder query, String keyword) {
        applyExactMatch(query, keyword);
        applyNormalMatch(query, keyword);
        if (keyword.length() >= MIN_FUZZY_KEYWORD_LENGTH) {
            applyFuzzyMatch(query, keyword);
        }
    }

    /** 분석된 단어 사이에 한 자리의 간격을 허용하되, 문구가 함께 나온 상품에 가장 큰 가중치를 준다. */
    static void applyExactMatch(BoolQuery.Builder query, String keyword) {
        query.should(match -> match.matchPhrase(phrase -> phrase
            .field("productName")
            .query(keyword)
            .slop(1)
            .boost(2.0f)));
    }

    /** 한국어 분석기가 나눈 단어 중 하나라도 상품명에 있으면 후보로 남긴다. */
    static void applyNormalMatch(BoolQuery.Builder query, String keyword) {
        query.should(match -> match.match(term -> term
            .field("productName")
            .query(keyword)
            .operator(Operator.Or)
            .boost(1.0f)));
    }

    /** 첫 글자가 같고 한 글자까지 다른 단어도 찾는다. 오타로 찾은 상품은 낮은 가중치를 받는다. */
    static void applyFuzzyMatch(BoolQuery.Builder query, String keyword) {
        // 상품명 전체와 짧은 검색어를 비교하면 길이 차이만으로 탈락하므로 단어 단위로 비교한다.
        query.should(match -> match.match(term -> term
            .field("productName.word")
            .query(keyword)
            .fuzziness("1")
            .prefixLength(1)
            .boost(0.3f)));
    }

    static void applyStatusFilter(BoolQuery.Builder query) {
        var statuses = ProductDocument.PURCHASABLE_STATUSES.stream().map(FieldValue::of).toList();
        query.filter(filter -> filter.terms(terms -> terms.field("status").terms(values -> values.value(statuses))));
    }

    /** 상위 카테고리를 선택해도 그 아래 매대에 속한 상품을 찾는다. */
    static void applyCategoryFilter(BoolQuery.Builder query, List<String> categoryCodes) {
        if (categoryCodes == null || categoryCodes.isEmpty()) {
            return;
        }

        var codes = categoryCodes.stream().map(FieldValue::of).toList();
        var category = new BoolQuery.Builder();
        category.should(match -> match.terms(terms -> terms.field("productCategoryPathCodes")
            .terms(values -> values.value(codes))));
        category.should(match -> match.terms(terms -> terms.field("productCategoryCode")
            .terms(values -> values.value(codes))));
        category.minimumShouldMatch("1");
        query.filter(filter -> filter.bool(category.build()));
    }

    static void applyPriceFilter(BoolQuery.Builder query, Long priceMin, Long priceMax) {
        if (priceMin == null && priceMax == null) {
            return;
        }

        query.filter(filter -> filter.range(builder -> {
            var range = builder.field("price");
            if (priceMin != null) {
                range = range.gte(JsonData.of(priceMin));
            }
            if (priceMax != null) {
                range = range.lte(JsonData.of(priceMax));
            }
            return range;
        }));
    }

    /** 검색창에 여러 단어를 입력하면 각각의 앞부분이 모두 일치하는 상품명만 제안한다. */
    public static NativeQuery autocomplete(String prefix, Pageable pageable) {
        var query = new BoolQuery.Builder();
        query.must(condition -> condition.match(match -> match
            .field("productName.ac")
            .query(prefix)
            .operator(Operator.And)));
        applyStatusFilter(query);

        return NativeQuery.builder()
            .withQuery(query.build()._toQuery())
            .withSourceFilter(FetchSourceFilter.of(AUTOCOMPLETE_SOURCE_FIELDS, null))
            .withPageable(pageable)
            .build();
    }

    /** 장바구니에 담긴 상품은 판매가 종료됐더라도 ID로 조회할 수 있다. */
    public static NativeQuery byIds(List<String> productIds, Pageable pageable) {
        return NativeQuery.builder()
            .withQuery(q -> q.ids(i -> i.values(productIds)))
            .withSourceFilter(FetchSourceFilter.of(null, EXCLUDED_SOURCE_FIELDS))
            .withPageable(pageable)
            .build();
    }
}
