package com.barofarm.ai.search.service;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSearchRequest;
import com.barofarm.ai.search.dto.ProductSummaryResponse;
import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.ai.search.repository.ProductQueryRepository;
import com.barofarm.dto.CustomPage;
import com.barofarm.exception.CustomException;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Service;

/** 상품 목록을 페이지 단위로 조회하고, 레시피에 부족한 재료별로 구매 후보를 찾는다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductSearchService {

    /** 한 페이지에 담을 수 있는 최대 상품 수 */
    private static final int MAX_PAGE_SIZE = 100;

    /** Elasticsearch의 기본 페이지 조회 한도(index.max_result_window). 건너뛴 상품 수도 포함한다. */
    private static final int MAX_RESULT_WINDOW = 10_000;

    private final ProductQueryRepository repository;

    private HybridSearchService hybridSearch;

    @Autowired(required = false)
    void enableHybridSearch(HybridSearchService search) {
        this.hybridSearch = search;
    }

    /** 페이지 번호는 0부터 시작한다. 검색어가 없으면 필터 조건만으로 조회한다. */
    public CustomPage<ProductSummaryResponse> search(ProductSearchRequest request, int page, int size) {
        Pageable pageable = toPageable(page, size);
        if (hybridSearch != null && request.keyword() != null && !request.keyword().isBlank()) {
            var hybridPage = hybridSearch.search(request, pageable);
            if (hybridPage.isPresent()) {
                return hybridPage.get();
            }
        }
        var hits = repository.search(request, pageable);
        return CustomPage.of(hits.getTotalHits(), toResponses(hits), pageable);
    }

    /** 별칭 사전 없이 요청한 재료명으로만 구매 후보를 찾는다. */
    public List<List<ProductDocument>> searchPurchaseCandidates(List<String> keywords, int sizePerKeyword) {
        return searchPurchaseCandidates(keywords, sizePerKeyword, IngredientAliases.EMPTY);
    }

    /**
     * 여러 재료를 한 번에 조회한다. 같은 재료의 별칭은 한 검색 조건으로 묶는다.
     * 요청 순서대로 재료마다 상품 목록 하나를 반환하며, 구매할 상품이 없으면 그 자리를 비워 둔다.
     */
    public List<List<ProductDocument>> searchPurchaseCandidates(List<String> keywords, int sizePerKeyword,
                                                                IngredientAliases aliases) {
        if (keywords == null || keywords.isEmpty()) {
            return List.of();
        }
        Pageable pageable = toPageable(0, sizePerKeyword);

        var namesByIngredient = keywords.stream().map(aliases::names).toList();
        var hitsByIngredient = repository.purchaseCandidates(namesByIngredient, pageable);
        if (hitsByIngredient.size() != keywords.size()) {
            // 순서가 어긋나면 다른 재료의 상품을 추천할 수 있어 모든 재료의 후보를 비운다.
            log.warn("multi-search 결과 수({})가 키워드 수({})와 달라 순서를 믿을 수 없어 전부 빈 결과로 돌립니다. keywords={}",
                hitsByIngredient.size(), keywords.size(), keywords);
            return Collections.nCopies(keywords.size(), List.of());
        }

        return hitsByIngredient.stream().map(this::purchasableProducts).toList();
    }

    private List<ProductDocument> purchasableProducts(SearchHits<ProductDocument> hits) {
        return hits.getSearchHits().stream()
            .map(SearchHit::getContent)
            .filter(ProductDocument::isPurchasable)
            .toList();
    }

    /** 첫 조회의 순위와 무관하게 상품 ID 순으로 다시 찾는다. 품절이거나 용도에 맞지 않는 상품은 개수에서 뺀다. */
    public List<ProductDocument> searchSuitableCandidates(List<String> names, int limit,
                                                          Predicate<ProductDocument> suitable) {
        Predicate<ProductDocument> canRecommend = product -> product.isPurchasable() && suitable.test(product);
        return repository.findCandidates(names, limit, canRecommend);
    }

    /** 장바구니 상품의 판매 정보와 분류를 한 번에 읽는다. */
    public List<ProductDocument> findByIds(List<UUID> productIds) {
        return productIds == null || productIds.isEmpty() ? List.of() : repository.findByIds(productIds);
    }

    private List<ProductSummaryResponse> toResponses(SearchHits<ProductDocument> hits) {
        return hits.getSearchHits().stream()
            .map(hit -> ProductSummaryResponse.from(hit.getContent()))
            .toList();
    }

    private Pageable toPageable(int page, int size) {
        if (page < 0) {
            throw new CustomException(SearchErrorCode.INVALID_PAGE);
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new CustomException(SearchErrorCode.INVALID_PAGE_SIZE);
        }
        // 페이지 번호가 매우 크면 int 범위를 넘어 작은 값으로 계산될 수 있다.
        long lastResultPosition = (page + 1L) * size;
        if (lastResultPosition > MAX_RESULT_WINDOW) {
            throw new CustomException(SearchErrorCode.PAGE_RANGE_EXCEEDED);
        }
        return PageRequest.of(page, size);
    }
}
