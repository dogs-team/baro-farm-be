package com.barofarm.ai.ingredient.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.barofarm.ai.ingredient.dto.IngredientEvidence;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import org.elasticsearch.client.ResponseException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 원문 검증이나 검색 색인 교체에 실패했을 때 사전 갱신을 요청하지 않는지 확인한다. */
class RecipePublishServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final IngredientAliasRepository store = mock(IngredientAliasRepository.class);
    private final AliasChangeSignal signal = mock(AliasChangeSignal.class);
    private final RecipePublishService publisher = new RecipePublishService(store, signal);

    @Test
    @DisplayName("다른 조리 단계에만 있는 문구를 인용하면 색인하기 전에 거절한다")
    void rejectsQuoteFromAnotherStep() throws Exception {
        var recipe = recipe();
        recipe.putArray("stepIngredientEvidence").addObject()
            .put("stepNumber", 2).put("key", "달걀").put("quote", "달걀");

        assertThatThrownBy(() -> publisher.publish(List.of(recipe)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Invalid ingredient citation");
        verifyNoInteractions(store, signal);
    }

    @Test
    @DisplayName("검색 가능한 레시피 수가 입력보다 적으면 검색 색인을 교체하지 않는다")
    void keepsActiveIndexWhenCountFallsShort() throws Exception {
        var recipe = recipe();
        prepareSnapshot(recipe, 0);

        assertThatThrownBy(() -> publisher.publish(List.of(recipe)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Incomplete recipe snapshot");
        verify(store, never()).request(eq("POST"), eq("/_aliases"), any());
        verifyNoInteractions(signal);
    }

    @Test
    @DisplayName("검색 색인 교체 응답에 오류가 포함되면 사전 갱신을 요청하지 않는다")
    void doesNotSignalAnUnconfirmedSwitch() throws Exception {
        var recipe = recipe();
        prepareSnapshot(recipe, 1);
        when(store.request(eq("POST"), eq("/_aliases"), any()))
            .thenReturn(json.createObjectNode().put("acknowledged", true).put("errors", true));

        assertThatThrownBy(() -> publisher.publish(List.of(recipe)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Recipe alias publication unconfirmed");
        verifyNoInteractions(signal);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("전환 응답이 유실되면 목표 색인만 활성일 때 갱신을 알리고 원래 예외를 유지한다")
    void checksActiveSnapshotAfterLostResponse(boolean activated) throws Exception {
        var recipe = recipe();
        prepareSnapshot(recipe, 1);
        String expected = "recipe-snapshot-" + IngredientEvidence.digest(json, List.of(recipe)).substring(0, 24);
        var lost = new UncheckedIOException(new IOException("응답 유실"));
        when(store.request(eq("POST"), eq("/_aliases"), any())).thenThrow(lost);
        when(store.activeRecipe()).thenReturn(activated ? expected : "recipe-snapshot-old");

        assertThatThrownBy(() -> publisher.publish(List.of(recipe))).isSameAs(lost);
        verify(signal, times(activated ? 1 : 0)).changed();
    }

    @Test
    @DisplayName("전환 응답을 잃고 활성 색인도 확인하지 못하면 갱신을 알리지 않고 처음 오류를 반환한다")
    void preservesSwitchFailureWhenActiveSnapshotIsUnknown() throws Exception {
        var recipe = recipe();
        prepareSnapshot(recipe, 1);
        var lost = new UncheckedIOException(new IOException("응답 유실"));
        when(store.request(eq("POST"), eq("/_aliases"), any())).thenThrow(lost);
        when(store.activeRecipe()).thenThrow(new IllegalStateException("Expected one published recipe snapshot"));

        assertThatThrownBy(() -> publisher.publish(List.of(recipe))).isSameAs(lost);
        verifyNoInteractions(signal);
    }

    @Test
    @DisplayName("색인 전환 자체가 거절된 경우는 응답 유실로 처리하지 않는다")
    void rejectsExplicitSwitchErrorWithoutReconciliation() throws Exception {
        var recipe = recipe();
        prepareSnapshot(recipe, 1);
        var rejected = new UncheckedIOException(mock(ResponseException.class));
        when(store.request(eq("POST"), eq("/_aliases"), any())).thenThrow(rejected);

        assertThatThrownBy(() -> publisher.publish(List.of(recipe))).isSameAs(rejected);
        verify(store, never()).activeRecipe();
        verifyNoInteractions(signal);
    }

    private void prepareSnapshot(ObjectNode recipe, int count) {
        String path = "/recipe-snapshot-" + IngredientEvidence.digest(json, List.of(recipe)).substring(0, 24);
        when(store.json()).thenReturn(json);
        when(store.request("GET", "/_alias/recipe", null))
            .thenReturn(json.createObjectNode().set("old", json.createObjectNode()));
        when(store.request("HEAD", path, null)).thenReturn(json.missingNode());
        when(store.request(eq("POST"), eq(path + "/_bulk"), anyString()))
            .thenReturn(json.createObjectNode().put("errors", false));
        var shards = json.createObjectNode().put("failed", 0);
        when(store.request("POST", path + "/_refresh", null))
            .thenReturn(json.createObjectNode().set("_shards", shards));
        when(store.request("GET", path + "/_count", null))
            .thenReturn(json.createObjectNode().put("count", count).set("_shards", shards));
    }

    private ObjectNode recipe() throws Exception {
        return (ObjectNode) json.readTree("""
            {
              "recipeId":"egg", "title":"달걀찜", "ingredientsText":"달걀 1개", "sourceRow":1,
              "sourceKind":"test", "sourceHash":"abc", "sourceCredit":"시험", "sourceUrl":"local",
              "normalizationVersion":"recipe-ko-v3", "steps":["달걀을 푼다.", "익힌다."],
              "ingredientKeys":["달걀"], "stepIngredientKeys":["달걀"],
              "ingredientEvidence":[{"key":"달걀", "quote":"달걀 1개", "form":"INGREDIENT"}],
              "stepIngredientEvidence":[{"stepNumber":1, "key":"달걀", "quote":"달걀"}]
            }
            """);
    }
}
