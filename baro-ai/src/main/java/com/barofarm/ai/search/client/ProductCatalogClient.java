package com.barofarm.ai.search.client;

import com.barofarm.ai.search.dto.CatalogProduct;
import com.barofarm.dto.CustomPage;
import com.barofarm.dto.ResponseDto;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/** 재색인할 상품을 쇼핑 서비스에서 조회한다. 같은 서비스를 호출하는 장바구니 클라이언트와 설정을 구분하기 위해 별도의 {@code contextId}를 쓴다. */
@FeignClient(name = "shopping-service", contextId = "productCatalogClient", path = "/api/v1/products")
public interface ProductCatalogClient {

    /** 페이지 번호는 0부터 시작한다. */
    @GetMapping
    ResponseDto<CustomPage<CatalogProduct>> getProducts(
        @RequestParam("page") int page,
        @RequestParam("size") int size);
}
