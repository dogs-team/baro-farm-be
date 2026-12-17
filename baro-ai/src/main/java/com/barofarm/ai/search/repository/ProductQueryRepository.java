package com.barofarm.ai.search.repository;

import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSearchRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Repository;

/** 상품 검색 결과는 전체 건수와 함께 반환하고, 추천과 자동완성에는 필요한 상품 문서를 읽어 온다. */
@Repository
@RequiredArgsConstructor
public class ProductQueryRepository {
    private static final int CANDIDATE_PAGE_SIZE = 64;
    private final ElasticsearchOperations operations;

    public SearchHits<ProductDocument> search(ProductSearchRequest request, Pageable page) {
        return operations.search(ProductQueryFactory.buildSearchQuery(request, page), ProductDocument.class);
    }

    public List<ProductDocument> autocomplete(String query, int size) {
        return documents(ProductQueryFactory.autocomplete(query, PageRequest.of(0, size)));
    }

    /** 장바구니 상품을 조회한다. 결과 순서가 입력과 다를 수 있어 상품 ID로 대조해야 한다. */
    public List<ProductDocument> findByIds(List<UUID> productIds) {
        var ids = productIds.stream().map(UUID::toString).toList();
        return documents(ProductQueryFactory.byIds(ids, PageRequest.of(0, ids.size())));
    }

    /** 재료별로 검색 조건을 하나씩 만들어 Elasticsearch에 한 번에 보낸다. 계란과 달걀 같은 별칭은 한 조건에 넣는다. */
    public List<SearchHits<ProductDocument>> purchaseCandidates(List<List<String>> names, Pageable page) {
        var queries = names.stream().map(group -> ProductQueryFactory.purchaseCandidates(group, page)).toList();
        return operations.multiSearch(queries, ProductDocument.class);
    }

    /** 조리 용도에 맞는 구매 후보가 부족할 때 상품 ID 순으로 다시 찾는다. */
    public List<ProductDocument> findCandidates(List<String> names, int limit, Predicate<ProductDocument> suitable) {
        var matches = new ArrayList<ProductDocument>();
        var query = candidateQueryById(names);
        while (matches.size() < limit) {
            var hits = operations.search(query, ProductDocument.class).getSearchHits();
            for (var hit : hits) {
                ProductDocument product = hit.getContent();
                if (!suitable.test(product)) {
                    continue;
                }
                matches.add(product);
                if (matches.size() == limit) {
                    return matches;
                }
            }
            if (hits.size() < CANDIDATE_PAGE_SIZE) {
                break;
            }
            // 한 페이지가 전부 부적합해도 마지막으로 검사한 상품 다음부터 읽어야 한다.
            query.setSearchAfter(hits.getLast().getSortValues());
        }
        return matches;
    }

    private NativeQuery candidateQueryById(List<String> names) {
        var firstPage = PageRequest.of(0, CANDIDATE_PAGE_SIZE);
        var candidates = ProductQueryFactory.purchaseCandidates(names, firstPage);
        // 검색 점수가 같은 상품도 다음 페이지에서 중복되거나 빠지지 않도록 고유한 ID로 정렬한다.
        return NativeQuery.builder()
            .withQuery(candidates.getQuery())
            .withPageable(candidates.getPageable())
            .withSourceFilter(candidates.getSourceFilter())
            .withSort(sort -> sort.field(field -> field.field("productId")))
            .build();
    }

    /** 상품 벡터와 검색어 벡터를 같은 모델로 만들었을 때만 두 벡터의 유사도를 비교할 수 있다. */
    public boolean usesEmbeddingModel(String model) {
        var mapping = operations.indexOps(ProductDocument.class).getMapping();
        return mapping.get("_meta") instanceof Map<?, ?> meta && model.equals(meta.get("embedding_model"));
    }

    public List<ProductDocument> vectorCandidates(ProductSearchRequest request, List<Float> vector, String sourceHash) {
        return documents(ProductQueryFactory.vectorCandidates(request, vector, sourceHash));
    }

    public List<ProductDocument> keywordCandidates(ProductSearchRequest request) {
        var query = ProductQueryFactory.buildSearchQuery(request, PageRequest.of(0, ProductQueryFactory.WINDOW));
        query.setPreference(ProductQueryFactory.SHARD_PREFERENCE);
        return documents(query);
    }

    private List<ProductDocument> documents(NativeQuery query) {
        SearchHits<ProductDocument> results = operations.search(query, ProductDocument.class);
        return results.getSearchHits().stream()
            .map(SearchHit::getContent).toList();
    }
}
