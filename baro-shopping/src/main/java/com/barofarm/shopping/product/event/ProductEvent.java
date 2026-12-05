package com.barofarm.shopping.product.event;

import com.barofarm.shopping.product.domain.category.ProductCategory;
import com.barofarm.shopping.product.domain.product.Product;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class ProductEvent {

    private ProductEventType type;
    private ProductEventData data;

    public static ProductEvent from(ProductEventType type, Product product) {
        ProductCategory category = ProductCategory.from(product.getCategory());
        ProductEventData data = ProductEventData.builder()
            .productId(product.getId())
            .productName(product.getProductName())
            .productCategoryId(category.id())
            .productCategoryName(category.name())
            .productCategoryCode(category.code())
            .productCategoryPathCodes(category.pathCodes())
            .productShelfCode(category.shelfCode())
            .categoryResolved(category.resolved())
            .price(product.getPrice())
            .status(product.getProductStatus().name())
            .updatedAt(Instant.now())
            .build();
        return ProductEvent.builder().type(type).data(data).build();
    }

    public enum ProductEventType {
        PRODUCT_CREATED,
        PRODUCT_UPDATED,
        PRODUCT_DELETED
    }

    @Getter
    @Builder
    public static class ProductEventData {
        private UUID productId;
        private String productName;
        private UUID productCategoryId;
        private String productCategoryName;
        private String productCategoryCode;
        private List<String> productCategoryPathCodes;
        private String productShelfCode;
        private boolean categoryResolved;
        private Long price;
        private String status;
        private Instant updatedAt;
    }
}
