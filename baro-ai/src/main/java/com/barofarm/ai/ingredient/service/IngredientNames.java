package com.barofarm.ai.ingredient.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;

/** 상품과 레시피, 사용자 요청에서 같은 재료를 찾도록 이름을 통일하고 가공 형태를 구분한다. */
public final class IngredientNames {
    /** 재료명 정규화 규칙의 버전. */
    public static final String VERSION = "ko-v2";
    private static final String DEFAULT_FORM = "INGREDIENT";
    private static final Policy POLICY;

    private record Policy(List<String> preparedPrefixes, Map<String, String> aliases, List<Form> forms) { }
    private record Form(String name, List<String> labels, List<String> categories) { }

    static {
        try (var input = new ClassPathResource("ingredients/forms.json").getInputStream()) {
            POLICY = new ObjectMapper().readValue(input, Policy.class);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private IngredientNames() { }

    /** ‘다진 마늘’에서 ‘다진’처럼 앞에 붙은 손질 표현을 한 번만 떼고 사전의 대표 이름을 찾는다. */
    public static String name(String term) {
        if (term == null) {
            return "";
        }
        String name = term.strip();
        for (String prefix : POLICY.preparedPrefixes()) {
            if (name.startsWith(prefix) && name.length() > prefix.length()) {
                name = name.substring(prefix.length()).strip();
                break;
            }
        }
        return POLICY.aliases().getOrDefault(name, name);
    }

    /**
     * 재료명에서 전분, 분말, 소스, 통조림 중 어떤 가공품인지 찾는다.
     * ‘분말 감자전분’은 forms.json에서 전분 규칙이 분말보다 앞서므로 전분으로 분류한다.
     */
    public static String form(String label) {
        for (Form form : POLICY.forms()) {
            for (String keyword : form.labels()) {
                if (label.contains(keyword)) {
                    return form.name();
                }
            }
        }
        return DEFAULT_FORM;
    }

    /** '감자 전분'에서 '감자'만 재료로 인식하지 않도록 바로 뒤에 가공 형태가 붙는지 확인한다. */
    public static boolean startsWithFormLabel(String suffix) {
        for (Form form : POLICY.forms()) {
            for (String keyword : form.labels()) {
                if (suffix.startsWith(keyword)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 상품 분류명이나 판매명이 가공품을 나타내면 재료명에도 그 종류가 있어야 한다. 예를 들어 감자전분을 감자로 줄일 수 없다. */
    public static boolean accepts(String key, String label, String category) {
        String sourceForm = determineSourceForm(label, category);
        return DEFAULT_FORM.equals(sourceForm) || sourceForm.equals(form(key));
    }

    private static String determineSourceForm(String label, String category) {
        // 상품 분류명이 '통조림'이면 판매명에 '통조림'이 없어도 통조림으로 본다.
        for (Form form : POLICY.forms()) {
            if (form.categories().contains(category)) {
                return form.name();
            }
        }
        return form(label);
    }
}
