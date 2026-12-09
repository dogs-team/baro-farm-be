package com.barofarm.ai.recommend.application;

import com.barofarm.ai.recommend.application.dto.RecipeRecommendReason;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class RecommendationMetrics {

    /** 장바구니 기반 레시피 추천 */
    public static final String RECIPE = "recipe";

    /** 모든 추천의 제공·빈 응답 수를 합산하는 카운터 이름. */
    private static final String METER_NAME = "recommendation.results";

    /** 추천 종류와 결과 사유별 카운터를 등록한다. */
    private final MeterRegistry meterRegistry;

    /**
     * 레시피 추천은 왜 비었는지까지 남긴다.
     *
     * 장바구니가 빈 경우와 모델 호출·원문 검증에 실패한 경우는 화면에 모두 빈 추천으로 보인다.
     * reason별 건수를 함께 남겨 각각의 빈도를 확인한다.
     */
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
