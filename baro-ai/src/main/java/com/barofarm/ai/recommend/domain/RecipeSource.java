package com.barofarm.ai.recommend.domain;

import java.util.List;
import java.util.Optional;
import org.springframework.data.annotation.Id;
import org.springframework.data.elasticsearch.annotations.Document;

/**
 * 공개 레시피 한 편의 원문이다. 데이터 수집기가 검사를 마친 문서만 {@code recipe} 별칭으로 게시한다.
 *
 * @param recipeId 제공처와 원본 식별자를 합친 키
 * @param title 원문 제목
 * @param ingredientsText 분량과 표기를 보존한 재료표
 * @param steps 원문 순서의 조리 단계
 * @param sourceUrl 제공처 주소
 * @param sourceCredit 원문에 표시할 출처 및 이용 조건
 * @param sourceKind 제공처 구분
 * @param sourceHash 원본 파일의 SHA-256
 * @param sourceRow 원본 파일 안의 행 번호
 * @param servingCount 제공처가 명시한 기준 인분, 정보가 없으면 null
 * @param sourceTip 제공처가 작성한 조리 팁, 제공처에 따라 비어 있을 수 있다
 */
@Document(indexName = "recipe", createIndex = false)
public record RecipeSource(
    @Id String recipeId,
    String title,
    String ingredientsText,
    List<String> steps,
    String sourceUrl,
    String sourceCredit,
    String sourceKind,
    String sourceHash,
    int sourceRow,
    Integer servingCount,
    String sourceTip,
    String normalizationVersion,
    List<String> ingredientKeys,
    List<String> stepIngredientKeys,
    List<Evidence> ingredientEvidence,
    List<StepEvidence> stepIngredientEvidence
) {
    public record Evidence(String key, String quote, String form) { }

    public record StepEvidence(int stepNumber, String key, String quote) { }

    public boolean hasIngredient(String key) {
        return ingredientKeys != null && ingredientKeys.contains(key);
    }

    /** 단계에서만 발견된 재료도 제외 요청에 반영한다. */
    public boolean usesIngredient(String key) {
        return hasIngredient(key) || stepIngredientKeys != null && stepIngredientKeys.contains(key);
    }

    /** 동일한 원문 인용에서 정규화된 이름 하나를 확정할 수 있어야 보유·구매 판정에 쓴다. */
    public Optional<String> ingredientKey(String quote) {
        if (quote == null || quote.isBlank() || ingredientEvidence == null || !ingredientsText.contains(quote)) {
            return Optional.empty();
        }
        var keys = ingredientEvidence.stream().filter(e -> quote.equals(e.quote()) && hasIngredient(e.key()))
            .map(Evidence::key).distinct().toList();
        return keys.size() == 1 ? Optional.of(keys.getFirst()) : Optional.empty();
    }

    public boolean hasIndexedQuote(String quote) {
        return ingredientKey(quote).isPresent();
    }

    public boolean supportsQuote(String quote, String key) {
        return ingredientKey(quote).filter(key::equals).isPresent();
    }
}
