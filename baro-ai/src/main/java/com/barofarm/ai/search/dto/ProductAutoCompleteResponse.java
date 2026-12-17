package com.barofarm.ai.search.dto;

import java.util.UUID;

/** 상품명이 같아도 선택한 상품을 구분할 수 있도록 자동완성 후보에 상품 ID를 함께 담는다. */
public record ProductAutoCompleteResponse(
    UUID productId,
    String productName
) {}
