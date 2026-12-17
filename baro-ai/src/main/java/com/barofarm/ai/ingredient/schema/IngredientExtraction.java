package com.barofarm.ai.ingredient.schema;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** 모델이 재료표와 조리 단계에서 찾은 재료명과 인용 문구를 담는다. 인용이 실제 원문에 있는지는 서버에서 확인한다. */
public record IngredientExtraction(
    @JsonProperty(required = true) List<Item> ingredients,
    @JsonProperty(required = true) List<Step> steps
) {
    public record Item(@JsonProperty(required = true) String key, @JsonProperty(required = true) String quote) { }

    public record Step(
        @JsonProperty(required = true) String key,
        @JsonProperty(required = true) String quote,
        @JsonProperty(required = true) int stepNumber
    ) { }
}
