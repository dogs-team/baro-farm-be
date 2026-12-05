package com.barofarm.shopping.product;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.barofarm.shopping.common.exception.GlobalExceptionHandler;
import com.barofarm.shopping.config.BaseRepositoryTest;
import com.barofarm.shopping.inventory.application.InventoryService;
import com.barofarm.shopping.inventory.application.dto.request.InventoryCreateCommand;
import com.barofarm.shopping.inventory.infrastructure.InventoryRepositoryAdapter;
import com.barofarm.shopping.inventory.infrastructure.InventoryReservationRepositoryAdapter;
import com.barofarm.shopping.product.application.CategoryQueryService;
import com.barofarm.shopping.product.application.ProductImageService;
import com.barofarm.shopping.product.application.ProductService;
import com.barofarm.shopping.product.domain.category.Category;
import com.barofarm.shopping.product.domain.product.Product;
import com.barofarm.shopping.product.domain.product.ProductStatus;
import com.barofarm.shopping.product.infrastructure.CategoryRepositoryAdapter;
import com.barofarm.shopping.product.infrastructure.ProductRepositoryAdapter;
import com.barofarm.shopping.product.presentation.CategoryQueryController;
import com.barofarm.shopping.product.presentation.ProductController;
import com.barofarm.storage.s3.S3ImageUploader;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@Import({
    ProductRepositoryAdapter.class, CategoryRepositoryAdapter.class, InventoryRepositoryAdapter.class,
    InventoryReservationRepositoryAdapter.class, InventoryService.class, ProductImageService.class,
    ProductService.class, CategoryQueryService.class
})
class ProductCategoryContractTest extends BaseRepositoryTest {

    @Autowired private ProductService products;
    @Autowired private CategoryQueryService categories;
    @Autowired private InventoryService inventory;
    @Autowired private EntityManager entityManager;
    @MockitoBean private S3ImageUploader imageUploader;

    private final UUID sellerId = UUID.randomUUID();
    private final ObjectMapper mapper = new ObjectMapper();
    private MockMvc mvc;
    private Category root;
    private Category shelf;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new ProductController(products), new CategoryQueryController(categories))
            .setControllerAdvice(new GlobalExceptionHandler())
            .addPlaceholderValue("api.v1", "/api/v1")
            .build();
        root = categoryRepository.save(Category.create("수산물", "SEAFOOD", null, 0, 1));
        shelf = categoryRepository.save(Category.create("생선", "FISH", root, 1, 1));
    }

    @Test
    @DisplayName("판매자는 대분류 아래 고정 매대를 선택하고 어종을 추가하지 않는다")
    void registerFishWithoutSpeciesCategory() throws Exception {
        mvc.perform(get("/api/v1/categories").param("parentId", shelf.getId().toString()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        submit(HttpMethod.POST, "/api/v1/products", shelf, 1500L)
            .andExpect(status().is2xxSuccessful())
            .andExpect(jsonPath("$.data.categoryId").value(shelf.getId().toString()))
            .andExpect(jsonPath("$.data.categoryCode").value("FISH"));
    }

    @Test
    void rejectUnknownAisleUnderRegisteredRoot() throws Exception {
        Category unlisted = categoryRepository.save(Category.create("꽁치", "SAURY", root, 1, 2));
        submit(HttpMethod.POST, "/api/v1/products", unlisted, 1500L).andExpect(status().is4xxClientError());
    }

    @Test
    void rejectRootWithoutChangingProductOrPrice() throws Exception {
        Product existing = saveProduct(shelf);
        submit(HttpMethod.PATCH, "/api/v1/products/" + existing.getId(), root, 2500L)
            .andExpect(status().is4xxClientError())
            .andExpect(jsonPath("$.message", containsString("하위")));
        Product persisted = reload(existing.getId());
        assertThat(persisted.getCategory().getId()).isEqualTo(shelf.getId());
        assertThat(persisted.getPrice()).isEqualTo(1500L);
    }

    private Product saveProduct(Category category) {
        Product product = productRepository.save(Product.create(sellerId, "손질 꽁치", "꽁치 세 마리", category, 1500L,
            ProductStatus.ON_SALE));
        inventory.createInventory(new InventoryCreateCommand(product.getId(), 10L, 1));
        return product;
    }

    private Product reload(UUID id) {
        entityManager.flush();
        entityManager.clear();
        return productRepository.findById(id).orElseThrow();
    }

    private ResultActions submit(HttpMethod method, String path, Category category, long price) throws Exception {
        var payload = mapper.createObjectNode();
        payload.put("productName", "손질 꽁치").put("description", "꽁치 세 마리")
            .put("categoryId", category.getId().toString()).put("price", price)
            .put("productStatus", "ON_SALE");
        payload.putArray("inventoryOptions").addObject().put("quantity", 10).put("unit", 1);
        var data = new MockMultipartFile("data", "data.json", MediaType.APPLICATION_JSON_VALUE,
            mapper.writeValueAsBytes(payload));
        return mvc.perform(multipart(method, path).file(data)
            .header("X-User-Id", sellerId.toString()).header("X-User-Role", "SELLER"));
    }
}
