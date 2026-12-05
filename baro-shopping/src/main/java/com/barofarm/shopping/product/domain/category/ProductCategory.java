package com.barofarm.shopping.product.domain.category;

import java.util.List;
import java.util.UUID;

/** 상품 조회와 색인 이벤트가 공유하는 고정 매대 경로. */
public record ProductCategory(UUID id, String code, String name, List<String> pathCodes, String shelfCode,
                              boolean resolved) {

    public static ProductCategory from(Category category) {
        if (category == null) {
            return new ProductCategory(null, null, null, List.of(), null, false);
        }
        String code = category.getCode();
        boolean resolved = category.isCategoryResolved();
        List<String> path = resolved ? List.of(category.getParent().getCode(), code) : List.of(code);
        return new ProductCategory(category.getId(), code, category.getName(), path, resolved ? code : null, resolved);
    }
}
