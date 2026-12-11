package com.barofarm.ai.ingredient.dto;

/** 관리자가 확인한 식재료 이름 쌍의 버전과 승인 또는 거절 결정. */
public record Review(String revision, String decision) { }
