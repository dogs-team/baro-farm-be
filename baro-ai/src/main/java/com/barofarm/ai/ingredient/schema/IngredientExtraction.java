package com.barofarm.ai.ingredient.schema;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** 원문과 대조하기 전의 모델 응답. */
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
