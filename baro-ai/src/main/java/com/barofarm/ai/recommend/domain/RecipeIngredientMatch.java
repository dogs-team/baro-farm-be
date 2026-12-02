package com.barofarm.ai.recommend.domain;

import java.util.regex.Pattern;

/** 원문 검색과 보유 판정이 같은 재료 표기를 인정하도록 한다. */
public final class RecipeIngredientMatch {

    private static final String PARTICLES = "(?:으로는|에서는|으로|에서|에는|에도|만|를|을|이|가|은|는|와|과|로|에|도|의|랑)?";
    // 원문에 실제 쓰인 알곡·품종 표기. 옥수수전분이나 옥수수맛 완제품은 원물 근거가 될 수 없다.
    private static final Pattern CORN = Pattern.compile("(?<![\\p{L}])(?:강원도)?(?:찰|단|초당)?옥수수"
        + "(?:\\h*알(?:맹이)?)?" + PARTICLES + "(?![\\p{L}]|\\h*(?:전분|가루|과자|통조림|콘|스낵))");

    private RecipeIngredientMatch() {
    }

    /** 한국어 조사는 허용하고 다른 단어의 일부만 일치하는 경우는 제외한다. */
    public static boolean contains(String text, String ingredient) {
        if (text == null || ingredient == null || ingredient.isBlank()) {
            return false;
        }
        Pattern pattern = "옥수수".equals(ingredient) ? CORN
            : Pattern.compile("(?<![\\p{L}])" + Pattern.quote(ingredient) + PARTICLES + "(?![\\p{L}])");
        return pattern.matcher(text).find();
    }
}
