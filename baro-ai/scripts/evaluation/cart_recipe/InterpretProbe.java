package com.barofarm.ai.recipe.service;

import com.barofarm.ai.ingredient.prompt.IngredientPrompts;
import com.barofarm.ai.recipe.prompt.RecipePrompts;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.List;
import java.util.Map;
import org.springframework.ai.converter.BeanOutputConverter;

/** 저장된 모델 응답을 현재 추천 서비스와 같은 기준으로 검증한다. */
public class InterpretProbe {
    public static void main(String[] args) throws Exception {
        var json = new ObjectMapper();
        var converter = new BeanOutputConverter<>(RecipeInterpretation.class);
        if (args.length == 0) {
            System.out.println(json.writeValueAsString(Map.of(
                "prompt", IngredientPrompts.EXTRACT_NAMES + "\n" + RecipePrompts.INTERPRET_CART,
                "schema", json.readTree(converter.getJsonSchema()))));
            return;
        }
        var input = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = input.readLine()) != null) {
            var row = json.readTree(line);
            var raw = converter.convert(row.get("raw").toString());
            String query = row.get("query").asText().strip();
            // 평가 입력에는 상품 색인이 없어 사용자 요청에서 추출한 조건만 검증한다.
            var result = RecipeInterpretationValidator.fromModel(raw, List.of(query), List.of());
            if ("normalized".equals(args[0])) {
                System.out.println("normalized=" + json.writeValueAsString(result.orElse(null)));
            } else {
                System.out.println("validation=" + result.isPresent());
            }
        }
    }
}
