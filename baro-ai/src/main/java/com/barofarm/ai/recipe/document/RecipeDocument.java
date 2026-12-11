package com.barofarm.ai.recipe.document;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import java.util.List;
import java.util.Optional;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.TypeAlias;
import org.springframework.data.elasticsearch.annotations.Document;

/**
 * 공개 레시피 한 편의 원문이다. 공공데이터와 사용자가 직접 등록한 글을 같은 검색 조건으로 읽는다.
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
@TypeAlias("com.barofarm.ai.recipe.source.RecipeSource")
@Document(indexName = "recipe", createIndex = false)
public record RecipeDocument(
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
    public static final String USER_PREFIX = "USER:";
    public static final String USER_INDEX = "recipe-user";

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

    /** 원문이 요구하는 횟감 용도를 판매명에서 확인한다. 단계의 근거도 같은 재료에 연결되어야 한다. */
    public boolean requiresRawFish(String quote, IngredientAliases aliases) {
        if (mentionsRawFish(quote)) {
            return true;
        }
        var key = ingredientKey(quote);
        return key.isPresent() && stepIngredientEvidence != null && stepIngredientEvidence.stream()
            .anyMatch(e -> aliases.matches(key.get(), e.key()) && e.stepNumber() > 0 && e.stepNumber() <= steps.size()
                && steps.get(e.stepNumber() - 1).contains(e.quote()) && mentionsRawFish(steps.get(e.stepNumber() - 1))
                && (mentionsRawFish(e.quote()) || stepIngredientEvidence.stream()
                    .filter(other -> other.stepNumber() == e.stepNumber())
                        .allMatch(other -> aliases.matches(e.key(), other.key()))));
    }

    public boolean suitableProduct(String quote, String name, IngredientAliases aliases) {
        return !requiresRawFish(quote, aliases) || mentionsRawFish(name) && compatibleWithRawFish(name);
    }

    public boolean usableCartProduct(String quote, String name, IngredientAliases aliases) {
        return !requiresRawFish(quote, aliases) || compatibleWithRawFish(name);
    }

    private static boolean compatibleWithRawFish(String name) {
        return name != null && !name.matches(".*(?:가열|구이용|매운탕용|조림용|불가|금지|비권장|아님|아니|아닙|아닌|않|불가능|비추천|불인정).*")
            && !name.matches(".*(?:횟감용?|횟용|회용|생식용)\\s*[:(（]?\\s*[xX×].*");
    }

    private static final java.util.regex.Pattern SASHIMI_USE = java.util.regex.Pattern.compile("(?<![일다0-9])회용");

    private static boolean mentionsRawFish(String text) {
        return text != null && (text.contains("횟감") || text.contains("횟용")
            || SASHIMI_USE.matcher(text).find()
            || text.contains("생식용"));
    }

    public boolean hasIndexedQuote(String quote) {
        return ingredientKey(quote).isPresent();
    }
}
