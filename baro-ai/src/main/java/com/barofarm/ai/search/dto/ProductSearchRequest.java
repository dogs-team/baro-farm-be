package com.barofarm.ai.search.dto;

import java.util.List;

/**
 * 상품 검색에 적용할 검색어와 필터를 담는다.
 *
 * @param keyword 없거나 공백뿐이면 상품명 조건을 생략한다.
 * @param categoryCodes 여러 개를 지정하면 하나라도 일치하는 상품을 찾는다.
 * @param priceMin 이 가격 이상인 상품만 포함한다(원).
 * @param priceMax 이 가격 이하인 상품만 포함한다(원).
 */
public record ProductSearchRequest(
    String keyword,
    List<String> categoryCodes,
    Long priceMin,
    Long priceMax
) {
}
