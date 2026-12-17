package com.barofarm.ai.recipe.dto;

import java.util.UUID;

/** 같은 상품도 옵션마다 itemId가 다를 수 있다. 상품 조회에는 productId를 쓴다. */
public record CartItemInfo(UUID itemId, UUID productId, String productName) { }
