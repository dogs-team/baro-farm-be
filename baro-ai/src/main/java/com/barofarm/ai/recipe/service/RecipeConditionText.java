package com.barofarm.ai.recipe.service;

import com.barofarm.ai.ingredient.service.IngredientNames;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 요청 해석과 원문 검증에서 재료나 도구가 문장에 실제로 등장하는지 확인한다. */
final class RecipeConditionText {
    private static final Set<String> PARTICLES = Set.of("", "으로는", "에서는", "으로", "에서", "에는", "에도",
        "만", "를", "을", "이", "가", "은", "는", "와", "과", "로", "에", "도", "의", "랑", "이랑", "하고");
    private static final List<String> DISHES = List.of("구이", "전", "조림", "볶음", "국", "찌개", "탕", "죽");

    private RecipeConditionText() { }

    /** 사용자의 말에서 재료명을 찾는다. '두부전이 좋아'는 두부를 언급한 것으로 본다. */
    static boolean contains(String message, String quote) {
        if (quote == null || quote.isBlank()) {
            return false;
        }
        // '김치 말고 김을 넣어 줘'에서는 첫 번째 김이 단어의 일부다. 두 번째 김까지 확인해야 한다.
        int start = message.indexOf(quote);
        while (start >= 0) {
            if (isIngredientAt(message, start, quote.length())) {
                return true;
            }
            start = message.indexOf(quote, start + 1);
        }
        return false;
    }

    private static boolean isIngredientAt(String message, int start, int length) {
        // '모시조개' 중간에 있는 '조개'처럼 앞 글자와 이어진 경우는 건너뛴다.
        if (start > 0 && Character.isLetterOrDigit(message.codePointBefore(start))) {
            return false;
        }
        int end = start + length;
        // '감자 전분'은 띄어쓰기가 있어도 감자와 다른 재료다.
        if (IngredientNames.startsWithFormLabel(message.substring(end).stripLeading())) {
            return false;
        }
        int wordEnd = end;
        while (wordEnd < message.length() && Character.isLetterOrDigit(message.codePointAt(wordEnd))) {
            wordEnd += Character.charCount(message.codePointAt(wordEnd));
        }
        return allowedEnding(message.substring(end, wordEnd));
    }

    /** '두부를'의 '를'과 '두부전이'의 '전이'를 허용한다. '두부전골용기'처럼 다른 단어가 이어지면 거절한다. */
    private static boolean allowedEnding(String tail) {
        if (PARTICLES.contains(tail)) {
            return true;
        }
        for (String dish : DISHES) {
            if (tail.startsWith(dish) && PARTICLES.contains(tail.substring(dish.length()))) {
                return true;
            }
        }
        return false;
    }

    /** '팬은'처럼 조사가 붙은 도구명도 찾는다. 바로 뒤에 '소스' 같은 가공식품 표기가 오면 건너뛴다. */
    static boolean toolMention(String message, String tool) {
        if (blank(message) || blank(tool)) {
            return false;
        }
        var matches = mentionPattern(tool).matcher(message);
        while (matches.find()) {
            String tail = message.substring(matches.start() + tool.length()).stripLeading();
            if (!IngredientNames.startsWithFormLabel(tail)) {
                return true;
            }
        }
        return false;
    }

    /** '김을'은 김을 언급한 것으로 보지만 '김치'의 첫 글자는 재료명으로 보지 않는다. */
    static boolean mentions(String value, String term) {
        return !blank(value) && !blank(term) && mentionPattern(term).matcher(value).find();
    }

    private static Pattern mentionPattern(String term) {
        // 사용자가 쓴 괄호나 점도 글자 그대로 찾도록 Pattern.quote로 감싼다.
        return Pattern.compile("(?<![\\p{L}])" + Pattern.quote(term)
            + "(?:으로는|에서는|으로|에서|에는|에도|만|를|을|이|가|은|는|와|과|로|에|도|의|랑)?(?![\\p{L}])");
    }

    static String text(String value) {
        return value == null ? "" : value;
    }

    static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
