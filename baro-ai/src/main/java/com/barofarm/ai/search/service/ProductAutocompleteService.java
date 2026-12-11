package com.barofarm.ai.search.service;

import com.barofarm.ai.search.dto.ProductAutoCompleteResponse;
import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.ai.search.repository.ProductQueryRepository;
import com.barofarm.exception.CustomException;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

/** 자동완성 검색어의 길이와 결과 개수를 확인하고 같은 요청은 캐시에서 읽는다. */
@Service
@RequiredArgsConstructor
public class ProductAutocompleteService {

    /** 자동완성 후보 최대 개수 */
    private static final int MAX_AUTOCOMPLETE_SIZE = 20;

    /** 자동완성을 시작할 최소 입력 길이 */
    private static final int MIN_AUTOCOMPLETE_QUERY_LENGTH = 2;

    private final ProductQueryRepository repository;

    /**
     * 입력 중인 접두어로 상품명 후보를 찾습니다.
     *
     * 흔한 접두어는 여러 사용자가 반복해서 보내므로 결과를 인스턴스 안에 잠시 기억합니다(크기·유지 시간은
     * {@code CacheConfig}). 상품 상태가 바뀌면 그 시간만큼 지연 반영될 수 있으나, 자동완성은 후보를
     * 보여 주는 용도라 허용 가능한 수준으로 판단했습니다 — 근거: docs/decisions/001-autocomplete-caching.md
     *
     * @param query 사용자가 입력 중인 검색어 접두어 (2글자 미만이면 빈 목록)
     * @param size 반환할 최대 개수 (1~20)
     */
    @Cacheable(value = "autocomplete", key = "#query + '-' + #size")
    public List<ProductAutoCompleteResponse> autocomplete(String query, int size) {
        if (size < 1 || size > MAX_AUTOCOMPLETE_SIZE) {
            throw new CustomException(SearchErrorCode.INVALID_AUTOCOMPLETE_SIZE);
        }

        // 2글자 미만 입력은 후보가 너무 넓어 의미가 없다 — ES를 부르지 않고 즉시 빈 목록이다.
        if (query == null || query.length() < MIN_AUTOCOMPLETE_QUERY_LENGTH) {
            return List.of();
        }

        return repository.autocomplete(query, size).stream()
            .map(document -> new ProductAutoCompleteResponse(document.getProductId(), document.getProductName()))
            .toList();
    }
}
