package com.barofarm.ai.search.service;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSearchRequest;
import com.barofarm.ai.search.dto.ProductSummaryResponse;
import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.ai.search.repository.ProductQueryRepository;
import com.barofarm.dto.CustomPage;
import com.barofarm.exception.CustomException;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Service;

/** 검색 조건을 확인하고 검색 방식과 구매 가능한 상품을 결정한다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductSearchService {

    /** 한 페이지에 담을 수 있는 최대 상품 수 */
    private static final int MAX_PAGE_SIZE = 100;

    /** Elasticsearch가 한 번에 훑을 수 있는 최대 결과 위치 (index.max_result_window 기본값) */
    private static final int MAX_RESULT_WINDOW = 10_000;

    private final ProductQueryRepository repository;

    /**
     * 키워드 및 다중 필터 조건에 부합하는 상품 목록을 페이징 조회합니다.
     *
     * @param request 검색 요청 파라미터 (키워드, 카테고리 목록, 가격 범위)
     * @param page 0부터 시작하는 페이지 번호
     * @param size 페이지당 상품 수 (1~100)
     */
    public CustomPage<ProductSummaryResponse> search(ProductSearchRequest request, int page, int size) {
        Pageable pageable = toPageable(page, size);
        var hits = repository.search(request, pageable);
        return CustomPage.of(hits.getTotalHits(), toResponses(hits), pageable);
    }

    /**
     * 부족 재료 상품 조회처럼 키워드 여러 개를 한 번에 찾을 때 씁니다. 키워드마다 `search`를 따로 부르면
     * ES 왕복이 키워드 수만큼 순차로 늘어나므로(2026-09-06 감사 cart-recipe/005 A-2), 같은 쿼리를
     * 키워드 수만큼 만들어 `_msearch` 한 번으로 보냅니다.
     *
     * 배치 안의 쿼리 하나가 실패하면 Spring Data ES는 그 항목을 결과에서 빼고 자리를 당겨 버립니다(어느 것이
     * 실패했는지는 알 수 없습니다). 그러면 호출자가 순서로 맞추는 대응이 어긋나므로, 결과 수가 키워드 수와
     * 다르면 전부 빈 목록으로 돌려줍니다 — 상품 카드 하나를 엉뚱한 재료에 붙이는 것보다 카드가 빠지는 쪽이 낫습니다.
     *
     * @param keywords       찾을 키워드 목록 (빈 목록이면 빈 결과)
     * @param sizePerKeyword 키워드당 최대 상품 수 (1~100)
     * @return 요청한 키워드 순서와 1:1로 대응하는 상품 목록의 목록
     */
    public List<List<ProductDocument>> searchPurchaseCandidates(List<String> keywords, int sizePerKeyword) {
        return searchPurchaseCandidates(keywords, sizePerKeyword, IngredientAliases.EMPTY);
    }

    public List<List<ProductDocument>> searchPurchaseCandidates(List<String> keywords, int sizePerKeyword,
                                                                IngredientAliases aliases) {
        if (keywords == null || keywords.isEmpty()) {
            return List.of();
        }
        Pageable pageable = toPageable(0, sizePerKeyword);

        var names = keywords.stream().map(aliases::names).toList();
        var hitsPerKeyword = repository.purchaseCandidates(names, pageable);
        if (hitsPerKeyword.size() != keywords.size()) {
            log.warn("multi-search 결과 수({})가 키워드 수({})와 달라 순서를 믿을 수 없어 전부 빈 결과로 돌립니다. keywords={}",
                hitsPerKeyword.size(), keywords.size(), keywords);
            return keywords.stream().map(k -> List.<ProductDocument>of()).toList();
        }

        // 재료별 결과 순서를 유지하며 실제 구매할 수 있는 식품만 반환한다.
        return hitsPerKeyword.stream().map(hits -> hits.getSearchHits().stream()
            .map(hit -> hit.getContent()).filter(ProductDocument::isPurchasable).toList()).toList();
    }

    /** 용도 조건이 앞선 SKU를 탈락시킨 경우 안정적인 ID 순으로 후속 판매 상품까지 확인한다. */
    public List<ProductDocument> searchSuitableCandidates(List<String> names, int limit,
                                                          java.util.function.Predicate<ProductDocument> suitable) {
        return repository.findCandidates(names, limit, product -> product.isPurchasable() && suitable.test(product));
    }

    /** 장바구니 상품의 판매 정보와 분류를 한 번에 읽는다. */
    public List<ProductDocument> findByIds(List<UUID> productIds) {
        return productIds == null || productIds.isEmpty() ? List.of() : repository.findByIds(productIds);
    }

    /**
     * 검색 히트를 응답 항목 목록으로 변환합니다.
     */
    private List<ProductSummaryResponse> toResponses(SearchHits<ProductDocument> hits) {
        return hits.getSearchHits().stream()
            .map(hit -> ProductSummaryResponse.from(hit.getContent()))
            .toList();
    }

    /**
     * 페이징 파라미터를 검증하고 Pageable로 변환합니다.
     * 범위를 벗어나면 ES가 400을 돌려주거나(from + size 초과) 응답이 무제한으로 커지므로 진입부에서 끊습니다.
     */
    private Pageable toPageable(int page, int size) {
        if (page < 0) {
            throw new CustomException(SearchErrorCode.INVALID_PAGE);
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new CustomException(SearchErrorCode.INVALID_PAGE_SIZE);
        }
        if ((long) (page + 1) * size > MAX_RESULT_WINDOW) {
            throw new CustomException(SearchErrorCode.PAGE_RANGE_EXCEEDED);
        }
        return PageRequest.of(page, size);
    }
}
