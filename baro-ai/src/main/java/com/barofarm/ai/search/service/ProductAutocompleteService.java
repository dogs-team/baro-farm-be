package com.barofarm.ai.search.service;

import com.barofarm.ai.search.dto.ProductAutoCompleteResponse;
import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.ai.search.repository.ProductQueryRepository;
import com.barofarm.exception.CustomException;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

/** 검색창에 입력한 단어의 앞부분으로 자동완성할 상품명을 찾는다. */
@Service
@RequiredArgsConstructor
public class ProductAutocompleteService {

    private static final int MAX_SUGGESTIONS = 20;
    private static final int MIN_QUERY_LENGTH = 2;

    private final ProductQueryRepository productRepository;

    /**
     * 입력한 검색어와 후보 개수가 같으면 반복 조회를 줄이기 위해 이전 결과를 재사용한다.
     * 캐시가 만료될 때까지 판매가 끝난 상품도 후보에 남을 수 있다.
     */
    @Cacheable(value = "autocomplete", key = "#query + '-' + #size")
    public List<ProductAutoCompleteResponse> autocomplete(String query, int size) {
        // 짧은 검색어라도 후보 개수가 잘못된 요청은 거절해야 한다.
        if (size < 1 || size > MAX_SUGGESTIONS) {
            throw new CustomException(SearchErrorCode.INVALID_AUTOCOMPLETE_SIZE);
        }

        // 한 글자로는 후보가 너무 많아 상품을 좁히기 어렵다.
        if (query == null || query.length() < MIN_QUERY_LENGTH) {
            return List.of();
        }

        var products = productRepository.autocomplete(query, size);
        return products.stream()
            .map(product -> new ProductAutoCompleteResponse(product.getProductId(), product.getProductName()))
            .toList();
    }
}
