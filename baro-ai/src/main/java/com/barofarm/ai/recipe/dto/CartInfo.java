package com.barofarm.ai.recipe.dto;

import java.util.List;

/** 쇼핑 서비스의 장바구니 응답 중 추천에 필요한 항목만 읽는다. */
public record CartInfo(
    List<CartItemInfo> items
) { }
