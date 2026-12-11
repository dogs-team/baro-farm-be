package com.barofarm.ai.recipe.repository;

import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

/** 사용자 글을 공공데이터 교체와 독립적으로 저장한다. 작성자 ID는 추천용 원문에 포함하지 않는다. */
@Repository
@RequiredArgsConstructor
public class RegisteredRecipeRepository {
    private static final String PATH = "/" + RecipeDocument.USER_INDEX;
    private final IngredientAliasRepository store;

    public void create(UUID author, RecipeDocument recipe) {
        ensureIndex();
        ObjectNode source = store.json().valueToTree(recipe);
        source.put("authorId", author.toString());
        var result = store.request("PUT", PATH + "/_create/" + recipe.recipeId() + "?refresh=true", source);
        if (!"created".equals(result.path("result").asText())) {
            throw new IllegalStateException("레시피 저장을 확인하지 못했습니다.");
        }
    }

    private void ensureIndex() {
        if (!store.request("HEAD", PATH, null).isMissingNode()) {
            return;
        }
        var properties = RecipeRepository.indexProperties();
        properties.put("authorId", Map.of("type", "keyword", "index", false, "doc_values", false));
        try {
            store.request("PUT", PATH, Map.of("mappings", Map.of("dynamic", "strict", "properties", properties)));
        } catch (UncheckedIOException failure) {
            // 동시에 들어온 첫 등록 요청이 먼저 색인을 만들 수 있다.
            if (store.request("HEAD", PATH, null).isMissingNode()) {
                throw failure;
            }
        }
    }
}
