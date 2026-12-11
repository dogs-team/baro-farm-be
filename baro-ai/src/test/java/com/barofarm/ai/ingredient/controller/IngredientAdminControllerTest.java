package com.barofarm.ai.ingredient.controller;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.barofarm.ai.common.exception.GlobalExceptionHandler;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.barofarm.ai.ingredient.service.AliasChangeSignal;
import com.barofarm.ai.ingredient.service.IngredientAdminService;
import com.barofarm.ai.ingredient.service.RecipePublishService;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class IngredientAdminControllerTest {
    private final IngredientAliasRepository store = mock(IngredientAliasRepository.class);
    private final AliasChangeSignal signal = mock(AliasChangeSignal.class);
    private final IngredientAdminService service = new IngredientAdminService(store, signal, true);
    private final IngredientAdminController controller =
        new IngredientAdminController("token", service, mock(RecipePublishService.class));
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
        .setControllerAdvice(new GlobalExceptionHandler()).addPlaceholderValue("api.v1", "/api/v1").build();

    @Test
    void invalidTokenCannotInitializeDictionary() throws Exception {
        mvc.perform(post("/api/v1/search/admin/ingredients/initialize").header("X-Admin-Token", "wrong"))
            .andExpect(status().isForbidden());

        verifyNoInteractions(store, signal);
    }

    @Test
    void resumeOnlySignalsChangesForTheSameCatalog() throws Exception {
        when(store.request("GET", "/", null))
            .thenReturn(JsonNodeFactory.instance.objectNode().put("cluster_uuid", "local"));

        String path = "/api/v1/search/admin/ingredients/resume";
        mvc.perform(post(path).header("X-Admin-Token", "token").contentType("application/json")
            .content("{\"cluster\":\"other\"}")).andExpect(status().isBadRequest());
        verifyNoInteractions(signal);

        mvc.perform(post(path).header("X-Admin-Token", "token").contentType("application/json")
            .content("{\"cluster\":\"local\"}")).andExpect(status().isOk());
        verify(signal).changed();
    }
}
