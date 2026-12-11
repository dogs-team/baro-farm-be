package com.barofarm.ai.recipe.dto;

import java.util.List;

/**
 * 후속 질문에서 클라이언트가 전달하는 대화 문맥.
 *
 * @param messages 오래된 것부터 나열한 사용자 발화. 마지막 항목이 이번 질문이다.
 * @param currentRecipeId 직전에 화면에 표시한 원문 ID
 */
public record ChatRequest(List<String> messages, String currentRecipeId) { }
