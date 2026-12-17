package com.barofarm.ai.recipe.service;

import com.barofarm.ai.recipe.dto.RecipeRecommendReason;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 추천이 비어 있는 이유를 구분하기 위해 응답 유무와 세부 사유를 따로 집계한다. */
@Component
@RequiredArgsConstructor
public class RecommendationMetrics {

    public static final String RECIPE = "recipe";

    private static final String METER_NAME = "recommendation.results";

    private final MeterRegistry meterRegistry;

    public void recordRecipe(RecipeRecommendReason reason) {
        Counter.builder(METER_NAME)
            .tag("type", RECIPE)
            .tag("outcome", reason == RecipeRecommendReason.OK ? "served" : "empty")
            .description("추천 API가 항목을 돌려줬는지 여부")
            .register(meterRegistry)
            .increment();

        Counter.builder(METER_NAME + ".reason")
            .tag("reason", reason.name().toLowerCase(java.util.Locale.ROOT))
            .description("레시피 추천 응답이 그 모양이 된 이유별 건수")
            .register(meterRegistry)
            .increment();
    }
}
