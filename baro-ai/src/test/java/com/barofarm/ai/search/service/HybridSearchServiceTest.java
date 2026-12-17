package com.barofarm.ai.search.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSummaryResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 상품명 검색과 의미 검색을 합칠 때 표시할 상품 정보와 순서를 검증한다. */
class HybridSearchServiceTest {

    @Test
    @DisplayName("양쪽에서 2위인 상품은 한쪽에서만 1위인 상품보다 앞서고 상품명 검색의 이름을 표시한다")
    void combinesBothRanksButDisplaysKeywordProductOnlyOnce() {
        UUID sharedId = new UUID(0, 3);
        var byName = List.of(product(new UUID(0, 1), "감자"), product(sharedId, "수미감자 2kg"));
        var byMeaning = List.of(product(new UUID(0, 2), "햇감자"), product(sharedId, "수미감자"));

        var ranked = HybridSearchService.fuse(byName, byMeaning);

        assertThat(ranked).extracting(ProductSummaryResponse::productName)
            .containsExactly("수미감자 2kg", "감자", "햇감자");
    }

    @Test
    @DisplayName("동점 상품은 상품 ID를 문자열로 비교해 7로 시작하는 ID를 8로 시작하는 ID보다 먼저 표시한다")
    void ordersEqualScoresByIdText() {
        var first = UUID.fromString("70000000-0000-0000-0000-000000000000");
        var second = UUID.fromString("80000000-0000-0000-0000-000000000000");

        var ranked = HybridSearchService.fuse(List.of(product(second, "알감자")), List.of(product(first, "감자")));

        assertThat(ranked).extracting(ProductSummaryResponse::productId).containsExactly(first, second);
    }

    private static ProductDocument product(UUID id, String name) {
        return new ProductDocument(id, name, null, "CAT", "채소", 1000L, "ON_SALE", Instant.EPOCH, null, null);
    }
}
