package com.barofarm.ai.search.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.ai.search.repository.ProductQueryRepository;
import com.barofarm.exception.CustomException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;

/** 자동완성 입력을 거절하거나 후보 없이 응답할 때 Elasticsearch 조회를 생략하는지 확인한다. */
class ProductAutocompleteServiceTest {

    private ElasticsearchOperations operations;
    private ProductAutocompleteService service;

    @BeforeEach
    void setUp() {
        operations = mock(ElasticsearchOperations.class);
        service = new ProductAutocompleteService(new ProductQueryRepository(operations));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {"토마, 0", "토마, 21", "토, 0", "null, 21"})
    @DisplayName("요청한 후보 개수가 범위를 벗어나면 검색어가 짧아도 INVALID_AUTOCOMPLETE_SIZE로 거절한다")
    void autocomplete_invalidSize_rejectedBeforeCheckingQuery(String query, int size) {
        assertThatThrownBy(() -> service.autocomplete(query, size))
            .isInstanceOf(CustomException.class)
            .extracting("errorCode").isEqualTo(SearchErrorCode.INVALID_AUTOCOMPLETE_SIZE);
        verifyNoInteractions(operations);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {"토, 1", "토, 5", "'', 20", "null, 5"})
    @DisplayName("요청한 후보 개수가 유효하고 입력이 두 글자 미만이면 조회 없이 빈 목록을 반환한다")
    void autocomplete_shortQuery_emptyWithoutLookup(String query, int size) {
        assertThat(service.autocomplete(query, size)).isEmpty();
        verifyNoInteractions(operations);
    }
}
