package com.barofarm.ai.ingredient.controller;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.barofarm.ai.common.exception.GlobalExceptionHandler;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.barofarm.ai.ingredient.service.AliasChangeSignal;
import com.barofarm.ai.ingredient.service.IngredientAdminService;
import com.barofarm.ai.ingredient.service.RecipePublishService;
import com.barofarm.ai.search.exception.SearchErrorCode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 재료 사전 관리 요청을 거절할 때 HTTP 상태와 응답 본문이 같은 오류를 알리는지 확인한다. */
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
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.status").value(403))
            .andExpect(jsonPath("$.data").value(nullValue()))
            .andExpect(jsonPath("$.message").value(SearchErrorCode.ADMIN_TOKEN_INVALID.getMessage()));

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

    @Test
    @DisplayName("관리자가 검토한 뒤 상품이나 레시피의 근거가 바뀌면 승인을 거절한다")
    void approvingAnOutdatedReviewReturnsConflict() throws Exception {
        givenReviewStatus("PENDING");
        when(store.reserveReview("eggs", "old", "APPROVE")).thenReturn(true);

        mvc.perform(post("/api/v1/search/admin/ingredients/reviews/eggs")
            .header("X-Admin-Token", "token").contentType("application/json")
            .content("{\"revision\":\"old\",\"decision\":\"APPROVE\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.status").value(409))
            .andExpect(jsonPath("$.data").value(nullValue()))
            .andExpect(jsonPath("$.message").value(SearchErrorCode.INGREDIENT_REVIEW_CONFLICT.getMessage()));
    }

    @Test
    @DisplayName("이미 승인한 두 재료명은 같은 버전으로 다시 거절할 수 없다")
    void cannotReverseAnApprovedDecisionForTheSameRevision() throws Exception {
        givenReviewStatus("APPROVE");
        when(store.reserveReview("eggs", "current", "REJECT")).thenReturn(true);

        mvc.perform(post("/api/v1/search/admin/ingredients/reviews/eggs")
            .header("X-Admin-Token", "token").contentType("application/json")
            .content("{\"revision\":\"current\",\"decision\":\"REJECT\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.message").value(SearchErrorCode.INGREDIENT_REVIEW_CONFLICT.getMessage()));
    }

    @Test
    @DisplayName("사전 갱신 전에 같은 결정을 다시 제출하면 첫 요청만 접수한다")
    void rejectingTheCurrentRevisionSucceedsOnlyOnce() throws Exception {
        givenReviewStatus("PENDING");
        when(store.reserveReview("eggs", "current", "REJECT")).thenReturn(true, false);

        var reject = post("/api/v1/search/admin/ingredients/reviews/eggs")
            .header("X-Admin-Token", "token").contentType("application/json")
            .content("{\"revision\":\"current\",\"decision\":\"REJECT\"}");
        mvc.perform(reject).andExpect(status().isOk()).andExpect(jsonPath("$.data").value(true));
        mvc.perform(reject).andExpect(status().isConflict())
            .andExpect(jsonPath("$.message").value(SearchErrorCode.INGREDIENT_REVIEW_CONFLICT.getMessage()));
    }

    @Test
    @DisplayName("재료 검토 요청의 JSON을 읽을 수 없으면 본문 형식 오류와 400을 반환한다")
    void malformedReviewReturnsBadRequest() throws Exception {
        mvc.perform(post("/api/v1/search/admin/ingredients/reviews/eggs")
            .header("X-Admin-Token", "token").contentType("application/json").content("{"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.status").value(400))
            .andExpect(jsonPath("$.data").value(nullValue()))
            .andExpect(jsonPath("$.message").value("요청 본문(JSON) 형식이 올바르지 않습니다."));
    }

    @Test
    @DisplayName("검토 목록 조회가 실패하면 저장소의 오류 내용을 응답에 노출하지 않고 500을 반환한다")
    void repositoryFailureReturnsGenericError() throws Exception {
        when(store.request("GET", IngredientAliasRepository.HEAD + "?_source_includes=reviewPairs", null))
            .thenThrow(new IllegalStateException("내부 저장소 연결 실패"));

        mvc.perform(get("/api/v1/search/admin/ingredients/reviews").header("X-Admin-Token", "token"))
            .andExpect(status().isInternalServerError())
            .andExpect(jsonPath("$.status").value(500))
            .andExpect(jsonPath("$.data").value(nullValue()))
            .andExpect(jsonPath("$.message").value("서버 내부 오류가 발생했습니다"));
    }

    @ParameterizedTest
    @DisplayName("양끝 공백을 뺀 이름이 같거나 비어 있으면 400으로 철회를 거절한다")
    @ValueSource(strings = {"[\"계란 \",\"계란\"]", "[\" \",\"달걀\"]", "[\"계란\",\" \"]", "[null,\"달걀\"]"})
    void rejectsInvalidWithdrawal(String body) throws Exception {
        givenDictionary();
        withdraw(body).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.status").value(400))
            .andExpect(jsonPath("$.data").value(nullValue()));
        verifyNoInteractions(store, signal);
    }

    @ParameterizedTest
    @DisplayName("두 이름을 어느 순서로 보내도 양끝 공백만 뺀 철회가 저장되면 갱신을 알린다")
    @CsvSource({"계란,달걀", "달걀,계란", "토마토 케첩,케찹"})
    void acceptsCreatedWithdrawal(String first, String second) throws Exception {
        givenDictionary();
        var body = Map.of("withdraw", List.of(first, second));
        when(store.request("POST", IngredientAliasRepository.QUEUE + "/_doc?refresh=true", body))
            .thenReturn(JsonNodeFactory.instance.objectNode().put("result", "created"));

        withdraw("[\" " + first + " \",\" " + second + " \"]")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data").value(true));
        verify(store).request("POST", IngredientAliasRepository.QUEUE + "/_doc?refresh=true", body);
        verify(signal).changed();
    }

    @ParameterizedTest
    @DisplayName("철회 저장을 확인할 수 없으면 갱신을 알리지 않고 503을 반환한다")
    @ValueSource(strings = {"404", "empty", "io", "updated"})
    void rejectsUnconfirmedWithdrawal(String failure) throws Exception {
        givenDictionary();
        var body = Map.of("withdraw", List.of("계란", "달걀"));
        var write = when(store.request("POST", IngredientAliasRepository.QUEUE + "/_doc?refresh=true", body));
        switch (failure) {
            case "404" -> write.thenReturn(MissingNode.getInstance());
            case "empty" -> write.thenReturn(JsonNodeFactory.instance.objectNode());
            case "io" -> write.thenThrow(new UncheckedIOException(new IOException("응답 유실")));
            case "updated" -> write.thenReturn(JsonNodeFactory.instance.objectNode().put("result", "updated"));
            default -> throw new IllegalArgumentException(failure);
        }

        withdraw("[\"계란\",\"달걀\"]").andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.status").value(503))
            .andExpect(jsonPath("$.message").isNotEmpty())
            .andExpect(jsonPath("$.data").value(nullValue()));
        verifyNoInteractions(signal);
        verify(store).request("POST", IngredientAliasRepository.QUEUE + "/_doc?refresh=true", body);
    }

    private ResultActions withdraw(String body) throws Exception {
        return mvc.perform(post("/api/v1/search/admin/ingredients/withdraw")
            .header("X-Admin-Token", "token").contentType("application/json").content(body));
    }

    private void givenDictionary() {
        when(store.request("GET", IngredientAliasRepository.HEAD + "?_source=false", null))
            .thenReturn(JsonNodeFactory.instance.objectNode().put("found", true));
    }

    private void givenReviewStatus(String status) {
        var document = JsonNodeFactory.instance.objectNode();
        document.putObject("_source").putObject("reviewPairs").putObject("eggs")
            .put("status", status).put("revision", "current");
        when(store.request("GET", IngredientAliasRepository.HEAD + "?_source_includes=reviewPairs", null))
            .thenReturn(document);
    }
}
