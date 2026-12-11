package com.barofarm.ai.search.repository;

import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSearchRequest;
import java.util.ArrayList;
import java.util.List;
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

/** 상품 색인에서 검색과 추천에 필요한 조건별 조회를 실행한다. */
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

    public List<ProductDocument> findByIds(List<UUID> productIds) {
        var ids = productIds.stream().map(UUID::toString).toList();
        return documents(ProductQueryFactory.byIds(ids, PageRequest.of(0, ids.size())));
    }

    /** 한 재료의 여러 이름을 하나의 질의로 묶어 재료 순서대로 한 번에 보낸다. */
    public List<SearchHits<ProductDocument>> purchaseCandidates(List<List<String>> names, Pageable page) {
        var queries = names.stream().map(group -> ProductQueryFactory.purchaseCandidates(group, page)).toList();
        return operations.multiSearch(queries, ProductDocument.class);
    }

    /** 조건에 맞는 상품이 충분할 때까지 상품 ID 순으로 다음 페이지를 읽는다. */
    public List<ProductDocument> findCandidates(List<String> names, int limit, Predicate<ProductDocument> suitable) {
        var found = new ArrayList<ProductDocument>();
        var base = ProductQueryFactory.purchaseCandidates(names, PageRequest.of(0, CANDIDATE_PAGE_SIZE));
        var query = NativeQuery.builder().withQuery(base.getQuery()).withPageable(base.getPageable())
            .withSourceFilter(base.getSourceFilter()).withSort(s -> s.field(f -> f.field("productId"))).build();
        while (found.size() < limit) {
            var hits = operations.search(query, ProductDocument.class).getSearchHits();
            for (var hit : hits) {
                var doc = hit.getContent();
                if (suitable.test(doc)) {
                    found.add(doc);
                    if (found.size() == limit) {
                        return found;
                    }
                }
            }
            if (hits.size() < CANDIDATE_PAGE_SIZE) {
                break;
            }
            query.setSearchAfter(hits.getLast().getSortValues());
        }
        return found;
    }

    private List<ProductDocument> documents(NativeQuery query) {
        return operations.search(query, ProductDocument.class).getSearchHits().stream()
            .map(SearchHit::getContent).toList();
    }
}
