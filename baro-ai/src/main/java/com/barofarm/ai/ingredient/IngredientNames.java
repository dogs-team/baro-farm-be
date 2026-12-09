package com.barofarm.ai.ingredient;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;

/** 상품·레시피·사용자 발화에 공통으로 적용하는 재료 표기와 가공 형태. */
public final class IngredientNames {
    public static final String VERSION = "ko-v2";
    private static final String DEFAULT_FORM = "INGREDIENT";
    private static final Policy POLICY;
    public static final String INSTRUCTIONS;
    public static final String PRODUCT_INSTRUCTIONS;

    private record Policy(List<String> preparedPrefixes, Map<String, String> aliases, List<Form> forms) { }
    private record Form(String name, List<String> labels, List<String> categories) { }

    static {
        try (var input = new ClassPathResource("ingredients/forms.json").getInputStream()) {
            POLICY = new ObjectMapper().readValue(input, Policy.class);
            PRODUCT_INSTRUCTIONS = new ClassPathResource("ingredients/prompts/product-index.txt")
                .getContentAsString(StandardCharsets.UTF_8);
            INSTRUCTIONS = new ClassPathResource("ingredients/prompts/" + VERSION + ".txt")
                .getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private IngredientNames() { }

    public static String name(String term) {
        if (term == null) {
            return "";
        }
        String key = term.strip();
        for (String prefix : POLICY.preparedPrefixes()) {
            if (key.startsWith(prefix) && key.length() > prefix.length()) {
                key = key.substring(prefix.length()).strip();
                break;
            }
        }
        return POLICY.aliases().getOrDefault(key, key);
    }

    public static String form(String label) {
        return POLICY.forms().stream().filter(f -> f.labels().stream().anyMatch(label::contains))
            .map(Form::name).findFirst().orElse(DEFAULT_FORM);
    }

    public static boolean startsWithFormLabel(String suffix) {
        return POLICY.forms().stream().flatMap(f -> f.labels().stream()).anyMatch(suffix::startsWith);
    }

    /** 매대가 특정 가공 형태이면 그 값을 우선한다. 판매명이 명확한 가공품도 원물로 축약할 수 없다. */
    public static boolean accepts(String key, String label, String category) {
        String sourceForm = POLICY.forms().stream().filter(f -> f.categories().contains(category))
            .map(Form::name).findFirst().orElseGet(() -> form(label));
        return DEFAULT_FORM.equals(sourceForm) || sourceForm.equals(form(key));
    }
}
