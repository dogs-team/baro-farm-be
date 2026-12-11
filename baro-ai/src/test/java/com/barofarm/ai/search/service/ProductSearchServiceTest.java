package com.barofarm.ai.search.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSearchRequest;
import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.ai.search.repository.ProductQueryRepository;
import com.barofarm.exception.CustomException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.query.Query;

/**
 * 검색 서비스의 ES 앞단 계약을 고정한다 — 페이징 입력 검증(ES를 부르기 전에 400으로 끊는다)과
 * 키워드 여러 개 조회가 `multiSearch` 한 번으로 끝나는 것. ES는 mock이다.
 *
 * 자동완성은 2026-09-09에 별도 서비스로 나가 `ProductAutocompleteServiceTest`가 맡는다.
 *
 * 검색 로그 적재·프로필 갱신 테스트는 2026-09-07에 지웠다 — 검색을 취향 신호에서 빼면서 그 경로 자체가
 * 없어졌다(docs/archive/taste-vector/005-signal-and-weight-simplification.md).
 */
class ProductSearchServiceTest {

    private ElasticsearchOperations operations;
    private ProductSearchService service;

    @BeforeEach
    void setUp() {
        operations = mock(ElasticsearchOperations.class);
        service = new ProductSearchService(new ProductQueryRepository(operations));
    }

    // ---- 페이징 검증 (keyword-search/001 A-4 계약) ----

    @Test
    @DisplayName("search — page가 음수면 INVALID_PAGE, ES는 부르지 않는다")
    void search_negativePage_rejected() {
        assertThatThrownBy(() -> service.search(keyword("사과"), -1, 10))
            .isInstanceOf(CustomException.class)
            .extracting("errorCode").isEqualTo(SearchErrorCode.INVALID_PAGE);
        verifyNoInteractions(operations);
    }

    @Test
    @DisplayName("search — size는 1~100, 0과 101은 INVALID_PAGE_SIZE")
    void search_sizeOutOfRange_rejected() {
        assertThatThrownBy(() -> service.search(keyword("사과"), 0, 0))
            .isInstanceOf(CustomException.class)
            .extracting("errorCode").isEqualTo(SearchErrorCode.INVALID_PAGE_SIZE);
        assertThatThrownBy(() -> service.search(keyword("사과"), 0, 101))
            .isInstanceOf(CustomException.class)
            .extracting("errorCode").isEqualTo(SearchErrorCode.INVALID_PAGE_SIZE);
        verifyNoInteractions(operations);
    }

    @Test
    @DisplayName("search — (page+1)×size가 10,000을 넘으면 PAGE_RANGE_EXCEEDED (ES max_result_window)")
    void search_beyondResultWindow_rejected() {
        // page 99 × size 101은 size에서 먼저 걸리므로, size 100 · page 100 → 10,100
        assertThatThrownBy(() -> service.search(keyword("사과"), 100, 100))
            .isInstanceOf(CustomException.class)
            .extracting("errorCode").isEqualTo(SearchErrorCode.PAGE_RANGE_EXCEEDED);
        verifyNoInteractions(operations);
    }

    @Test
    @DisplayName("search — 경계값 page 99 · size 100(정확히 10,000)은 통과한다")
    void search_exactlyResultWindow_allowed() {
        SearchHits<ProductDocument> empty = hits();
        when(operations.search(any(Query.class), eq(ProductDocument.class))).thenReturn(empty);

        service.search(keyword("사과"), 99, 100);

        verify(operations, times(1)).search(any(Query.class), eq(ProductDocument.class));
    }

    // ---- multi-search (cart-recipe/005 A-2) ----

    @Test
    @DisplayName("searchPurchaseCandidates — 키워드 3개면 쿼리 3개를 multiSearch 한 번으로 보내고 search는 부르지 않는다")
    void searchPurchaseCandidates_usesSingleMultiSearch() {
        // hits()가 안에서 mock을 stub하므로 when(...) 인자 안에서 만들면 Mockito가 중첩 stubbing으로 본다 — 먼저 만든다
        List<SearchHits<ProductDocument>> perKeyword =
            List.of(hits(document("대파 1단")), hits(), hits(document("새우젓 500g")));
        when(operations.multiSearch(anyList(), eq(ProductDocument.class))).thenReturn(perKeyword);

        List<List<ProductDocument>> result = service.searchPurchaseCandidates(List.of("대파", "겨자", "새우젓"), 2);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<? extends Query>> captor = ArgumentCaptor.forClass(List.class);
        verify(operations, times(1)).multiSearch(captor.capture(), eq(ProductDocument.class));
        verify(operations, never()).search(any(Query.class), eq(ProductDocument.class));
        assertThat(captor.getValue()).hasSize(3);

        assertThat(result).hasSize(3);
        assertThat(result.get(0)).extracting(ProductDocument::getProductName).containsExactly("대파 1단");
        assertThat(result.get(1)).isEmpty();
        assertThat(result.get(2)).extracting(ProductDocument::getProductName).containsExactly("새우젓 500g");
    }

    @Test
    @DisplayName("구매 후보는 정규화 재료명과 판매 상태를 필수 조건으로 쓴다")
    void searchPurchaseCandidates_requiresNormalizedIngredientName() {
        List<SearchHits<ProductDocument>> perKeyword = List.of(hits());
        when(operations.multiSearch(anyList(), eq(ProductDocument.class))).thenReturn(perKeyword);

        service.searchPurchaseCandidates(List.of("소고기"), 2);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<? extends Query>> captor = ArgumentCaptor.forClass(List.class);
        verify(operations).multiSearch(captor.capture(), eq(ProductDocument.class));

        NativeQuery built = (NativeQuery) captor.getValue().get(0);
        assertThat(built.getQuery().bool().filter()).anyMatch(f -> f.isTerm()
            && f.term().field().equals("normalizedIngredientName") && f.term().value().stringValue().equals("소고기"));
        assertThat(built.getQuery().bool().filter()).anyMatch(f -> f.isTerms() && f.terms().field().equals("status"));
    }

    @Test
    @DisplayName("searchPurchaseCandidates — 결과 수가 키워드 수와 다르면(배치 내 부분 실패) 전부 빈 목록으로 맞춘다")
    void searchPurchaseCandidates_partialFailure_returnsEmptyPerKeyword() {
        // Spring Data ES는 실패한 항목을 빼고 자리를 당기므로 2개만 돌아온 상황
        List<SearchHits<ProductDocument>> shorter = List.of(hits(document("대파 1단")), hits(document("새우젓 500g")));
        when(operations.multiSearch(anyList(), eq(ProductDocument.class))).thenReturn(shorter);

        List<List<ProductDocument>> result = service.searchPurchaseCandidates(List.of("대파", "겨자", "새우젓"), 2);

        assertThat(result).hasSize(3);
        assertThat(result).allSatisfy(perKeyword -> assertThat(perKeyword).isEmpty());
    }

    @Test
    @DisplayName("searchPurchaseCandidates — 빈 목록이면 ES를 부르지 않는다")
    void searchPurchaseCandidates_emptyKeywordsSkipsEs() {
        assertThat(service.searchPurchaseCandidates(List.of(), 2)).isEmpty();
        verify(operations, never()).multiSearch(anyList(), eq(ProductDocument.class));
    }

    // ---- helpers ----

    private static ProductSearchRequest keyword(String keyword) {
        return new ProductSearchRequest(keyword, null, null, null);
    }

    private static ProductDocument document(String name) {
        var doc = new ProductDocument(UUID.randomUUID(), name, null, "CAT", "젓갈", 1000L, "ON_SALE",
            null, "", null);
        org.springframework.test.util.ReflectionTestUtils.setField(doc, "normalizedIngredientName", name.split(" ")[0]);
        return doc;
    }

    @SuppressWarnings("unchecked")
    private static SearchHits<ProductDocument> hits(ProductDocument... documents) {
        List<SearchHit<ProductDocument>> hitList = java.util.Arrays.stream(documents)
            .map(doc -> {
                SearchHit<ProductDocument> hit = mock(SearchHit.class);
                when(hit.getContent()).thenReturn(doc);
                return hit;
            })
            .toList();
        SearchHits<ProductDocument> hits = mock(SearchHits.class);
        when(hits.getSearchHits()).thenReturn(hitList);
        when(hits.getTotalHits()).thenReturn((long) documents.length);
        return hits;
    }
}
