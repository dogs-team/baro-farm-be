package com.barofarm.ai.recommend.application;

import com.barofarm.ai.search.application.VectorProductSearchService;
import com.barofarm.ai.search.application.dto.product.ProductSummaryResponse;
import com.barofarm.ai.search.domain.ProductDocument;
import com.barofarm.ai.search.infrastructure.elasticsearch.ProductSearchRepository;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 상품 상세 페이지에서 현재 조회 중인 상품과 가장 유사한 상품들을 추천하는 애플리케이션 서비스입니다.
 *
 * [주요 동작 원리]
 * 1. 기준 상품 문서(ProductDocument)를 Elasticsearch에서 조회하여 사전 계산된 768차원 임베딩 벡터를 추출합니다.
 * 2. 기준 상품 본인은 추천 목록에 다시 나오지 않도록 제외 목록(excludeProductIds)에 포함합니다.
 * 3. 같은 하위 카테고리의 판매 가능한 후보를 상품명 벡터의 코사인 유사도 순서로 반환합니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SimilarProductRecommendService {

    private static final int MAX_DETAIL_PRODUCTS = 3;

    /** Elasticsearch에 색인된 상품 문서 및 임베딩 벡터를 조회하는 레포지토리 */
    private final ProductSearchRepository productSearchRepository;

    /** 판매 가능한 상품을 벡터 유사도 순서로 조회합니다. */
    private final VectorProductSearchService vectorProductSearchService;

    /** 추천 결과가 실제로 채워졌는지 지표로 남기는 컴포넌트 */
    private final RecommendationMetrics recommendationMetrics;

    /**
     * 기준 상품과 유사한 추천 상품 topK 목록을 반환합니다.
     *
     * @param productId 기준이 되는 상품의 고유 UUID
     * @param topK      추천받을 상품 최대 개수
     * @return 유사 상품 추천 응답 DTO 목록 (기준 상품·벡터·하위 카테고리 코드 누락 시 빈 리스트)
     */
    public List<ProductSummaryResponse> recommendSimilarProducts(UUID productId, int topK) {
        // 1. 요청 파라미터 검증
        // 조회를 시작하기 전에 확인해, 기준 상품이 없어 아래에서 일찍 반환되는 경우에도 같은 400이 나가게 한다.
        VectorRecommendPipeline.validateTopK(topK);

        // 2. 기준 상품 문서 조회 및 유효성 검증
        // Elasticsearch에서 상품 ID로 색인 문서를 조회합니다.
        // 상품이 존재하지 않는 경우 상세 페이지 전체 렌더링 장애를 방지하기 위해 예외를 던지지 않고 빈 리스트를 반환합니다.
        ProductDocument product = productSearchRepository.findById(productId)
            .orElse(null);

        if (product == null) {
            log.warn("유사 상품 추천을 위한 기준 상품을 찾을 수 없습니다. productId: {} (빈 리스트 반환)", productId);
            recommendationMetrics.record(RecommendationMetrics.SIMILAR, 0);
            return List.of();
        }

        // 3. 기준 상품의 임베딩 벡터 존재 여부 검증
        // 비동기 색인 작업 지연 등으로 임베딩 벡터가 아직 생성되지 않은 경우 조기 종료합니다.
        if (product.getVector() == null || product.getVector().length == 0) {
            log.warn("기준 상품 '{}'의 벡터가 존재하지 않습니다. 임베딩이 필요합니다. productId: {}",
                product.getProductName(), productId);
            recommendationMetrics.record(RecommendationMetrics.SIMILAR, 0);
            return List.of();
        }

        // 4. 기준 상품을 제외하고 가까운 후보를 유사도순으로 조회해 상품 카드로 반환한다.
        List<ProductSummaryResponse> results = vectorProductSearchService
            .findSimilarProductsInSameCategory(product, Math.min(topK, MAX_DETAIL_PRODUCTS))
            .stream()
            .map(ProductSummaryResponse::from)
            .toList();
        recommendationMetrics.record(RecommendationMetrics.SIMILAR, results.size());
        return results;
    }
}
