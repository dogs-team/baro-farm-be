package com.barofarm.ai.recipe.document;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.TypeAlias;
import org.springframework.data.elasticsearch.annotations.Document;

/**
 * 공공 레시피 원문과 검색용 재료명을 함께 담는다. 검색은 게시된 레시피 색인을 가리키는 {@code recipe}를 사용한다.
 * 이미 저장된 레시피도 읽을 수 있도록 {@code @TypeAlias}에 저장 당시의 클래스 이름을 남긴다.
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
 * @param sourceTip 제공처가 작성한 조리 팁. 제공처에 따라 비어 있을 수 있다
 * @param normalizationVersion 검색용 재료명을 정할 때 사용한 규칙의 버전
 * @param ingredientKeys 재료표에서 찾은 검색용 재료명
 * @param stepIngredientKeys 조리 단계에서 찾은 검색용 재료명
 * @param ingredientEvidence 재료표의 어느 구절에서 어떤 재료를 찾았는지 기록한 목록
 * @param stepIngredientEvidence 조리 단계 번호와 해당 단계에서 재료를 언급한 구절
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
    // 사용자가 등록한 레시피는 ID가 USER:로 시작하며 공공 레시피와 다른 색인에서 읽는다.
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

    /**
     * 원문 '다진 마늘 1큰술'에 연결된 검색명 '마늘'을 찾는다.
     * '대파와 양파'처럼 한 구절에 서로 다른 이름이 둘이면 어떤 상품을 찾아야 할지 몰라 빈 결과를 돌려준다.
     */
    public Optional<String> ingredientKey(String quote) {
        if (quote == null || quote.isBlank() || ingredientEvidence == null || !ingredientsText.contains(quote)) {
            return Optional.empty();
        }
        LinkedHashSet<String> matchingIngredientNames = new LinkedHashSet<>();
        for (Evidence entry : ingredientEvidence) {
            if (quote.equals(entry.quote()) && hasIngredient(entry.key())) {
                matchingIngredientNames.add(entry.key());
            }
        }
        if (matchingIngredientNames.size() != 1) {
            return Optional.empty();
        }
        return Optional.of(matchingIngredientNames.getFirst());
    }

    /** 재료표에 횟감 표시가 없으면 이 재료를 실제로 언급한 조리 단계에서도 용도를 확인한다. */
    public boolean requiresRawFish(String quote, IngredientAliases aliases) {
        if (mentionsRawFish(quote)) {
            return true;
        }
        Optional<String> key = ingredientKey(quote);
        if (key.isEmpty() || stepIngredientEvidence == null) {
            return false;
        }

        for (StepEvidence evidence : stepIngredientEvidence) {
            if (!aliases.matches(key.get(), evidence.key())) {
                continue;
            }
            int number = evidence.stepNumber();
            if (number < 1 || number > steps.size()) {
                continue;
            }
            String step = steps.get(number - 1);
            if (!step.contains(evidence.quote()) || !mentionsRawFish(step)) {
                continue;
            }

            // '횟감용 연어와 양파를 썬다'에서 양파까지 횟감으로 취급하지 않도록 인용 구절을 확인한다.
            if (mentionsRawFish(evidence.quote()) || onlyIngredientInStep(evidence, aliases)) {
                return true;
            }
        }
        return false;
    }

    /** 같은 단계에 기록된 재료가 모두 한 종류일 때만 단계 전체의 횟감 표시를 이 재료에 적용한다. */
    private boolean onlyIngredientInStep(StepEvidence target, IngredientAliases aliases) {
        for (StepEvidence other : stepIngredientEvidence) {
            if (other.stepNumber() == target.stepNumber() && !aliases.matches(target.key(), other.key())) {
                return false;
            }
        }
        return true;
    }

    /** 횟감이 필요한 요리에 새 상품을 추천하려면 판매명에서 '횟감용'이나 '생식용' 같은 표시를 확인해야 한다. */
    public boolean suitableProduct(String quote, String name, IngredientAliases aliases) {
        if (!requiresRawFish(quote, aliases)) {
            return true;
        }
        // 판매명에 '횟감'이 있어도 '횟감 불가'라면 추천에서 뺀다.
        return mentionsRawFish(name) && compatibleWithRawFish(name);
    }

    /** 이미 담은 상품은 횟감 표기가 없어도 가열 전용 등 명시적인 충돌이 없으면 허용한다. */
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
