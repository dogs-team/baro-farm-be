package com.barofarm.ai.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.barofarm.ai.ingredient.listener.AliasChangeListener;
import com.barofarm.ai.ingredient.service.IngredientAliasUpdateService;
import com.barofarm.ai.search.client.QueryEmbeddingClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;

class OptionalFeatureConfigTest {
    @Test
    @DisplayName("별도 설정이 없으면 검색어 임베딩과 재료 사전 자동 갱신을 시작하지 않는다")
    void optionalFeaturesRequireExplicitSettings() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(new MockEnvironment());
            context.register(QueryEmbeddingClient.class, IngredientAliasUpdateService.class, AliasChangeListener.class);
            context.refresh();

            assertThat(context.getBeansOfType(QueryEmbeddingClient.class)).isEmpty();
            assertThat(context.getBeansOfType(IngredientAliasUpdateService.class)).isEmpty();
            assertThat(context.getBeansOfType(AliasChangeListener.class)).isEmpty();
        }
    }
}
