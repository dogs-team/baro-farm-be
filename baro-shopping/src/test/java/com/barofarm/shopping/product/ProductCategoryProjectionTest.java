package com.barofarm.shopping.product;

import static org.assertj.core.api.Assertions.assertThat;

import com.barofarm.shopping.config.BaseRepositoryTest;
import com.barofarm.shopping.product.application.dto.ProductDetailInfo;
import com.barofarm.shopping.product.domain.category.Category;
import com.barofarm.shopping.product.domain.product.Product;
import com.barofarm.shopping.product.domain.product.ProductStatus;
import com.barofarm.shopping.product.event.ProductEvent;
import com.barofarm.shopping.product.event.ProductEvent.ProductEventType;
import com.barofarm.shopping.product.infrastructure.CategoryRepositoryAdapter;
import com.barofarm.shopping.product.infrastructure.ProductRepositoryAdapter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

@Import({ProductRepositoryAdapter.class, CategoryRepositoryAdapter.class})
class ProductCategoryProjectionTest extends BaseRepositoryTest {
    @Autowired private EntityManager entityManager;

    @Test
    void detailAndIndexEventIdentifyTheSameLeafAndBrowsingShelf() {
        Category root = categoryRepository.save(Category.create("채소·버섯", "VEG", null, 0, 0));
        Category shelf = categoryRepository.save(Category.create("감자·고구마", "TUBERS", root, 1, 0));
        Product product = Product.create(UUID.randomUUID(), "수미감자", "", shelf, 2500L, ProductStatus.ON_SALE);
        productRepository.save(product);
        entityManager.flush();
        entityManager.clear();
        Product stored = productRepository.findById(product.getId()).orElseThrow();
        ProductEvent event = ProductEvent.from(ProductEventType.PRODUCT_CREATED, stored);

        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        JsonNode detail = mapper.valueToTree(ProductDetailInfo.from(stored, List.of()));
        JsonNode indexed = mapper.valueToTree(event.getData());
        assertThat(detail.path("categoryCode").asText()).isEqualTo("TUBERS");
        assertThat(indexed.path("productCategoryCode").asText()).isEqualTo("TUBERS");
        for (JsonNode projection : List.of(detail, indexed)) {
            assertThat(projection.path("productCategoryPathCodes"))
                .isEqualTo(mapper.valueToTree(List.of("VEG", "TUBERS")));
            assertThat(projection.path("productShelfCode").asText()).isEqualTo("TUBERS");
            assertThat(projection.path("categoryResolved").asBoolean()).isTrue();
            assertThat(projection.has("recipeIngredientName")).isFalse();
        }
    }
}
