package com.barofarm.ai.ingredient.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashSet;
import org.apache.http.HttpVersion;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.message.BasicStatusLine;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** 재료 사전 갱신에 필요한 문서 ID와 다음 조회 위치를 Elasticsearch 응답별로 확인한다. */
class IndexCheckpointTest {
    private static final String REFRESHED = """
        {"_shards":{"failed":0}}
        """;
    private final RestClient client = mock(RestClient.class);
    private final ObjectMapper json = new ObjectMapper();
    private final IngredientAliasRepository store = new IngredientAliasRepository(client, json);
    private final LinkedHashSet<String> ids = new LinkedHashSet<>();

    @Test
    @DisplayName("사용자 레시피 색인이 없으면 빈 위치를 반환하고 상품 색인이 없으면 실패한다")
    void onlyUserRecipeIndexMayBeMissing() throws Exception {
        var missing = response(404, "{}");
        when(client.performRequest(any(Request.class))).thenReturn(missing);

        assertThat(IndexCheckpoint.USER_RECIPE.read(store).isEmpty()).isTrue();
        assertThatThrownBy(() -> IndexCheckpoint.PRODUCT.read(store)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("한 샤드의 변경 번호가 129개 늘면 128개까지만 처리하고 다른 샤드의 위치는 유지한다")
    void limitsEachShardIndependently() throws Exception {
        var previous = checkpoint("products", 10);
        var current = checkpoint("products", 139);
        var refreshed = response(200, REFRESHED);
        var changes = response(200, """
            {"timed_out":false,"_shards":{"failed":0},"hits":{"hits":[{"_id":"apple"}]}}
            """);
        when(client.performRequest(any(Request.class))).thenReturn(refreshed, changes);

        var next = IndexCheckpoint.PRODUCT.collect(store, previous, current, json.createObjectNode(), ids);

        assertThat(next).isEqualTo(checkpoint("products", 138));
        assertThat(current).isEqualTo(checkpoint("products", 139));
        assertThat(ids).containsExactly("product/apple");
    }

    @Test
    @DisplayName("사용자 레시피 색인이 교체되면 사전에 남은 사용자 레시피와 새 색인의 ID를 함께 모은다")
    void includesRemovedUserRecipesWithoutMixingInOtherSources() throws Exception {
        var known = json.readTree("""
            {"product/apple":[],"recipe/old":[],"recipe/USER:removed":[]}
            """);
        var refreshed = response(200, REFRESHED);
        var first = response(200, """
            {"_scroll_id":"a","timed_out":false,"_shards":{"failed":0},"hits":{"hits":[{"_id":"USER:new"}]}}
            """);
        var last = response(200, """
            {"_scroll_id":"b","timed_out":false,"_shards":{"failed":0},"hits":{"hits":[]}}
            """);
        var cleared = response(200, "{}");
        when(client.performRequest(any(Request.class))).thenReturn(refreshed, first, last, cleared);

        var next = IndexCheckpoint.USER_RECIPE.collect(store, checkpoint("old", 20), checkpoint("new", 1), known, ids);

        assertThat(next).isEqualTo(checkpoint("new", 1));
        assertThat(ids).containsExactly("recipe/USER:removed", "recipe/USER:new");

        var requests = ArgumentCaptor.forClass(Request.class);
        verify(client, times(4)).performRequest(requests.capture());
        var clearScroll = requests.getValue();
        assertThat(clearScroll.getMethod()).isEqualTo("DELETE");
        assertThat(clearScroll.getEndpoint()).isEqualTo("/_search/scroll");
        assertThat(json.readTree(clearScroll.getEntity().getContent()).at("/scroll_id/0").asText()).isEqualTo("b");
    }

    @Test
    @DisplayName("상품 변경 조회가 시간 초과되면 일부 문서만 사전에 반영하지 않도록 조회를 중단한다")
    void rejectsPartialSearchResults() throws Exception {
        var refreshed = response(200, REFRESHED);
        var timeout = response(200, """
            {"timed_out":true,"_shards":{"failed":0},"hits":{"hits":[{"_id":"apple"}]}}
            """);
        when(client.performRequest(any(Request.class))).thenReturn(refreshed, timeout);

        assertThatThrownBy(() -> IndexCheckpoint.PRODUCT.collect(
            store, checkpoint("products", 1), checkpoint("products", 3), json.createObjectNode(), ids))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Incomplete changed document lookup");
        assertThat(ids).isEmpty();
    }

    private ObjectNode checkpoint(String uuid, long firstShard) {
        var cursor = json.createObjectNode().put("uuid", uuid);
        cursor.putObject("shards").put("0", firstShard).put("1", 5L);
        return cursor;
    }

    private Response response(int status, String body) {
        var response = mock(Response.class);
        when(response.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, status, ""));
        when(response.getEntity()).thenReturn(new StringEntity(body, ContentType.APPLICATION_JSON));
        return response;
    }
}
