package com.barofarm.ai.search.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.barofarm.ai.search.client.ProductCatalogClient;
import com.barofarm.ai.search.dto.CatalogProduct;
import com.barofarm.ai.search.dto.ProductIndexRequest;
import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.dto.CustomPage;
import com.barofarm.dto.ResponseDto;
import com.barofarm.exception.CustomException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** 상품 재색인 요청의 페이지 범위와 중복 실행 제한, 쇼핑 서비스의 응답 처리 결과를 확인한다. */
class ProductReindexServiceTest {

    private ProductCatalogClient catalogClient;
    private ProductIndexService indexService;
    private ProductReindexService service;

    @BeforeEach
    void setUp() {
        catalogClient = mock(ProductCatalogClient.class);
        indexService = mock(ProductIndexService.class);
        service = new ProductReindexService(catalogClient, indexService);
    }

    @Test
    @DisplayName("쇼핑 서비스의 상품 정보와 다음 페이지 여부를 유지한다")
    void reindexPage_passesProductsToIndexService() {
        UUID productId = UUID.randomUUID();
        LocalDateTime changedAt = LocalDateTime.of(2026, 9, 1, 12, 0);
        stubCatalog(new CatalogProduct(
            productId, "제주 감귤 3kg", UUID.randomUUID(), "AGRI_FRUIT", "제철 과일", 12000L, "ON_SALE", changedAt, "제주에서 재배한 감귤입니다.",
            List.of("FRUIT", "CITRUS", "AGRI_FRUIT"), "CITRUS", true));

        var result = service.reindexPage(0, 20);

        ProductIndexRequest request = indexedProducts().getFirst();
        assertThat(request.productId()).isEqualTo(productId);
        assertThat(request.productName()).isEqualTo("제주 감귤 3kg");
        assertThat(request.description()).isEqualTo("제주에서 재배한 감귤입니다.");
        assertThat(request.status()).isEqualTo("ON_SALE");
        assertThat(request.productCategoryPathCodes()).containsExactly("FRUIT", "CITRUS", "AGRI_FRUIT");
        assertThat(request.productShelfCode()).isEqualTo("CITRUS");
        assertThat(request.categoryResolved()).isTrue();
        // 쇼핑 서비스의 수정 시각에 시간대가 없어 서버 시간대를 적용한다.
        assertThat(request.updatedAt()).isEqualTo(changedAt.atZone(java.time.ZoneId.systemDefault()).toInstant());

        assertThat(result.indexed()).isEqualTo(1);
        assertThat(result.hasNext()).isTrue();
    }

    @Test
    @DisplayName("상품 ID가 없는 항목은 색인에서 제외한다")
    void reindexPage_skipsProductsWithoutId() {
        stubCatalog(new CatalogProduct(
            null, "식별자 없음", null, "AGRI_X", "과일", 1000L, "ON_SALE", LocalDateTime.now(), null));

        assertThat(service.reindexPage(0, 20).indexed()).isZero();
        assertThat(indexedProducts()).isEmpty();
    }

    @Test
    @DisplayName("쇼핑 서비스가 상품 목록을 보내지 않으면 색인을 건너뛴다")
    void reindexPage_handlesEmptyResponse() {
        when(catalogClient.getProducts(anyInt(), anyInt())).thenReturn(ResponseDto.ok(null));

        var result = service.reindexPage(0, 20);

        assertThat(result.indexed()).isZero();
        assertThat(result.hasNext()).isFalse();
        verify(indexService, never()).indexProducts(anyList());
    }

    @Test
    @DisplayName("페이지 번호나 크기가 유효하지 않으면 쇼핑 서비스를 호출하지 않는다")
    void reindexPage_rejectsInvalidPaging() {
        for (int[] bad : new int[][] {{-1, 20}, {0, 0}, {0, 101}}) {
            assertThatThrownBy(() -> service.reindexPage(bad[0], bad[1]))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode").isEqualTo(SearchErrorCode.INVALID_PAGE_SIZE);
        }
        verify(catalogClient, never()).getProducts(anyInt(), anyInt());
    }

    @Test
    @DisplayName("한 페이지를 재색인하는 동안에는 다른 페이지의 재색인도 거절한다")
    void reindexPage_rejectsConcurrentRun() {
        UUID productId = UUID.randomUUID();
        stubCatalog(new CatalogProduct(
            productId, "사과", null, "AGRI_X", "과일", 1000L, "ON_SALE", LocalDateTime.now(), null));

        // 첫 페이지를 처리하는 중에 다른 재색인 요청이 들어온 상황이다.
        when(indexService.indexProducts(anyList())).thenAnswer(invocation -> {
            assertThatThrownBy(() -> service.reindexPage(1, 20))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode").isEqualTo(SearchErrorCode.REINDEX_ALREADY_RUNNING);
            return List.of();
        });

        service.reindexPage(0, 20);
        verify(indexService).indexProducts(anyList());
    }

    @Test
    @DisplayName("한 번 끝나면 잠금이 풀려 다음 페이지를 이어서 부를 수 있다")
    void reindexPage_releasesLockAfterRun() {
        stubCatalog(new CatalogProduct(
            UUID.randomUUID(), "사과", null, "AGRI_X", "과일", 1000L, "ON_SALE", LocalDateTime.now(), null));

        service.reindexPage(0, 20);

        assertThat(service.reindexPage(1, 20).indexed()).isEqualTo(1);
    }

    @Test
    @DisplayName("도매 자료의 등록 행 번호만 적힌 설명은 지우고 뒤에 상품 설명이 더 있으면 유지한다")
    void excludesOnlyTheImportMarker() {
        String marker = "로컬 개발용 도매 자료 등록 행 42";
        String description = marker + " 사과 1kg";
        stubCatalog(
            new CatalogProduct(UUID.randomUUID(), "배", null, null, null, 1000L, "ON_SALE", null, marker),
            new CatalogProduct(UUID.randomUUID(), "사과", null, null, null, 2000L, "ON_SALE", null, description));

        service.reindexPage(2, 10);

        verify(catalogClient).getProducts(2, 10);
        var requests = indexedProducts();
        assertThat(requests).extracting(ProductIndexRequest::description).containsExactly(null, description);
        assertThat(requests.getFirst().updatedAt()).isNull();
    }

    @Test
    @DisplayName("색인에 실패해도 같은 페이지를 다시 요청할 수 있다")
    void releasesLockAfterIndexFailure() {
        stubCatalog(new CatalogProduct(UUID.randomUUID(), "사과", null, null, null, 1000L, "ON_SALE", null, null));
        var failure = new IllegalStateException("색인 실패");
        when(indexService.indexProducts(anyList())).thenThrow(failure).thenReturn(List.of());

        assertThatThrownBy(() -> service.reindexPage(0, 20)).isSameAs(failure);
        assertThat(service.reindexPage(0, 20).indexed()).isEqualTo(1);
    }

    private List<ProductIndexRequest> indexedProducts() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ProductIndexRequest>> captor = ArgumentCaptor.forClass(List.class);
        verify(indexService).indexProducts(captor.capture());
        return captor.getValue();
    }

    private void stubCatalog(CatalogProduct... products) {
        CustomPage<CatalogProduct> page =
            new CustomPage<>(List.of(products), 0, 20, 100, 5, true, false, true, false);
        when(catalogClient.getProducts(anyInt(), anyInt())).thenReturn(ResponseDto.ok(page));
    }
}
