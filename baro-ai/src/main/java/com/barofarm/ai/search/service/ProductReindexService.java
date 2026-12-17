package com.barofarm.ai.search.service;

import com.barofarm.ai.search.client.ProductCatalogClient;
import com.barofarm.ai.search.dto.CatalogProduct;
import com.barofarm.ai.search.dto.ProductIndexRequest;
import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.dto.CustomPage;
import com.barofarm.dto.ResponseDto;
import com.barofarm.exception.CustomException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 쇼핑 서비스의 상품 목록을 한 페이지씩 읽어 검색 문서를 다시 채운다. 인덱스 자체는 지우지 않는다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductReindexService {

    private static final int MAX_PAGE_SIZE = 100;

    /** 같은 서버에서 재색인 요청이 겹치면 동일한 상품의 재료명 추출 비용이 중복될 수 있다. */
    private final AtomicBoolean running = new AtomicBoolean(false);

    private final ProductCatalogClient productCatalogClient;
    private final ProductIndexService productIndexService;

    /** 0부터 시작하는 페이지 번호와 상품 수(1~100)를 받는다. 상품 목록이 없으면 처리 건수를 0으로 반환한다. */
    public ReindexPageResult reindexPage(int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new CustomException(SearchErrorCode.INVALID_PAGE_SIZE);
        }
        if (!running.compareAndSet(false, true)) {
            throw new CustomException(SearchErrorCode.REINDEX_ALREADY_RUNNING);
        }

        try {
            ResponseDto<CustomPage<CatalogProduct>> response = productCatalogClient.getProducts(page, size);
            CustomPage<CatalogProduct> catalogPage = response != null ? response.data() : null;
            if (catalogPage == null || catalogPage.content() == null) {
                log.warn("상품 목록 응답이 비어 재색인을 건너뜁니다. page={}", page);
                return new ReindexPageResult(page, 0, 0, false);
            }

            // 상품 ID가 없으면 기존 검색 문서와 연결할 수 없다.
            List<ProductIndexRequest> requests = catalogPage.content().stream()
                .filter(product -> product.id() != null)
                .map(ProductReindexService::toIndexRequest)
                .toList();

            productIndexService.indexProducts(requests);

            log.info("재색인 완료 - page={}, 색인 {}건, 전체 {}건, 다음 페이지 {}",
                page, requests.size(), catalogPage.totalElements(), catalogPage.hasNext());

            return new ReindexPageResult(
                page, requests.size(), catalogPage.totalElements(), catalogPage.hasNext());
        } finally {
            running.set(false);
        }
    }

    private static ProductIndexRequest toIndexRequest(CatalogProduct product) {
        return new ProductIndexRequest(
            product.id(),
            product.productName(),
            product.categoryId(),
            product.categoryCode(),
            product.categoryName(),
            product.price(),
            product.productStatus(),
            toInstant(product.updatedAt()),
            productDescription(product.description()),
            product.productCategoryPathCodes(),
            product.productShelfCode(),
            product.categoryResolved());
    }

    /** 쇼핑 서비스가 보낸 수정 시각에는 시간대가 없어 서버의 시간대를 적용한다. */
    private static Instant toInstant(LocalDateTime updatedAt) {
        if (updatedAt == null) {
            return null;
        }
        return updatedAt.atZone(ZoneId.systemDefault()).toInstant();
    }

    private static String productDescription(String description) {
        // 로컬 상품 등록 스크립트가 설명란에 넣은 원본 행 번호는 상품 설명에서 제외한다.
        if (description != null && description.matches("로컬 개발용 도매 자료 등록 행 [0-9]+")) {
            return null;
        }
        return description;
    }

    /** 이번에 색인한 상품 수와 쇼핑 서비스가 알려 준 전체 상품 수, 다음 페이지 유무를 반환한다. */
    public record ReindexPageResult(int page, int indexed, long totalProducts, boolean hasNext) { }
}
