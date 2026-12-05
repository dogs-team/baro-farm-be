package com.barofarm.shopping.product.application.dto;

import com.barofarm.shopping.product.domain.category.ProductCategory;
import com.barofarm.shopping.product.domain.product.Product;
import com.barofarm.shopping.product.domain.product.ProductImage;
import com.barofarm.shopping.product.domain.product.ProductStatus;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public record ProductDetailInfo(
    UUID id,
    UUID sellerId,
    String productName,
    String description,
    UUID categoryId,
    String categoryCode,
    String categoryName,
    Long price,
    ProductStatus productStatus,
    LocalDateTime createdAt,
    LocalDateTime updatedAt,
    List<String> imageUrls,
    List<ProductInventoryOptionInfo> inventoryOptions,
    List<String> positiveReviewSummary,
    List<String> negativeReviewSummary,
    List<String> productCategoryPathCodes,
    String productShelfCode,
    boolean categoryResolved) {

  public static ProductDetailInfo from(
      Product product,
      List<ProductInventoryOptionInfo> inventoryOptions
  ) {
      return from(product, inventoryOptions, List.of(), List.of());
  }

  public static ProductDetailInfo from(
      Product product,
      List<ProductInventoryOptionInfo> inventoryOptions,
                                       List<String> positiveReviewSummary,
                                       List<String> negativeReviewSummary) {
      ProductCategory category = ProductCategory.from(product.getCategory());
      return new ProductDetailInfo(
          product.getId(),
          product.getSellerId(),
          product.getProductName(),
          product.getDescription(),
          category.id(),
          category.code(),
          category.name(),
          product.getPrice(),
          product.getProductStatus(),
          product.getCreatedAt(),
          product.getUpdatedAt(),
          product.getImages().stream()
              .map(ProductImage::getImageUrl)
              .toList(),
          inventoryOptions == null ? List.of() : inventoryOptions,
          positiveReviewSummary,
          negativeReviewSummary,
          category.pathCodes(),
          category.shelfCode(),
          category.resolved()
      );
  }
}
