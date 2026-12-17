package com.barofarm.ai.search.controller;

import com.barofarm.ai.search.dto.ProductAutoCompleteResponse;
import com.barofarm.ai.search.dto.ProductSearchRequest;
import com.barofarm.ai.search.dto.ProductSummaryResponse;
import com.barofarm.ai.search.service.ProductAutocompleteService;
import com.barofarm.ai.search.service.ProductSearchService;
import com.barofarm.dto.CustomPage;
import com.barofarm.dto.ResponseDto;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 검색 결과 목록과 검색창에 표시할 자동완성 후보를 제공한다. */
@Tag(name = "검색", description = "상품 검색 및 자동완성")
@RestController
@RequestMapping("${api.v1}/search")
@RequiredArgsConstructor
public class SearchController {

    private final ProductSearchService productSearchService;
    private final ProductAutocompleteService productAutocompleteService;

    /**
     * 검색어가 없으면 판매 중이거나 할인 중인 상품에 카테고리와 가격 조건만 적용한다.
     * 키워드 검색은 상품명을 대상으로 하며, 상품 문서에 저장된 판매자 설명은 검색하지 않는다.
     */
    @Operation(summary = "검색", description = "키워드로 상품 검색. 카테고리/가격 필터 선택 가능.")
    @GetMapping
    public ResponseDto<CustomPage<ProductSummaryResponse>> search(
        @Parameter(description = "검색어", example = "토마토", required = false) @RequestParam(required = false) String q,
        @Parameter(description = "카테고리 (복수 가능)") @RequestParam(required = false) List<String> categories,
        @Parameter(description = "최소 가격") @RequestParam(required = false) Long priceMin,
        @Parameter(description = "최대 가격") @RequestParam(required = false) Long priceMax,
        @Parameter(description = "페이지 번호 (0부터)") @RequestParam(defaultValue = "0") int page,
        @Parameter(description = "페이지 크기 (1~100)") @RequestParam(defaultValue = "10") int size
    ) {
        ProductSearchRequest request = new ProductSearchRequest(q, categories, priceMin, priceMax);
        return ResponseDto.ok(productSearchService.search(request, page, size));
    }

    /** 요청한 후보 개수가 유효하고 입력이 두 글자 미만이면 자동완성 후보를 빈 목록으로 돌려준다. */
    @Operation(summary = "자동완성", description = "키워드로 상품 자동완성")
    @GetMapping("/autocomplete")
    public ResponseDto<List<ProductAutoCompleteResponse>> autocomplete(
        @Parameter(description = "자동완성 검색어", example = "토마", required = true) @RequestParam String q,
        @Parameter(description = "자동완성 값 개수 (1~20)") @RequestParam(required = false, defaultValue = "5") int size
    ) {
        return ResponseDto.ok(productAutocompleteService.autocomplete(q, size));
    }
}
