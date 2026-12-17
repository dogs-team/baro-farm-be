package com.barofarm.ai.ingredient.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.List;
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

class IngredientAliasRepositoryTest {
    private final RestClient client = mock(RestClient.class);
    private final ObjectMapper json = new ObjectMapper();
    private final IngredientAliasRepository store = new IngredientAliasRepository(client, json);

    @Test
    @DisplayName("첫 게시에서는 모델 판정과 사전 사본을 저장한 뒤 현재 사전을 생성한다")
    void publishesVotesAndSnapshotBeforeCreatingDictionary() throws IOException {
        var next = dictionaryWithVotes();
        var created = response("""
            {"result":"created"}
            """);
        when(client.performRequest(any(Request.class))).thenReturn(created);

        store.publish(json.missingNode(), next);

        var writes = requests(3);
        var voteId = next.at("/groups/0/votes/0/documentId").asText();
        assertThat(voteId).startsWith("pair-votes-");
        assertThat(writes.get(0).getEndpoint()).isEqualTo("/ingredient-alias/_doc/" + voteId);
        assertThat(writes.get(1).getEndpoint()).startsWith("/ingredient-alias/_doc/snapshot-");
        var snapshot = json.readTree(writes.get(1).getEntity().getContent());
        assertThat(snapshot.has("reviewPairs")).isFalse();
        assertThat(snapshot.has("delta")).isFalse();
        assertThat(snapshot.at("/groups/0/votes/0/votes").isMissingNode()).isTrue();
        assertThat(snapshot.at("/groups/0/votes/0/documentId").asText()).isEqualTo(voteId);
        assertThat(writes.get(2).getEndpoint()).isEqualTo("/ingredient-alias/_doc/current?op_type=create");
        assertThat(next.path("version").asLong()).isOne();
    }

    @Test
    @DisplayName("모델 판정 저장을 확인할 수 없으면 사전을 게시하지 않는다")
    void stopsBeforePublishingWhenVoteWriteFails() throws IOException {
        var next = dictionaryWithVotes();
        var failed = response("{}");
        when(client.performRequest(any(Request.class))).thenReturn(failed);

        assertThatThrownBy(() -> store.publish(json.missingNode(), next))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Ingredient vote publication failed");
        verify(client).performRequest(any(Request.class));
        assertThat(next.at("/groups/0/votes/0/votes").isArray()).isTrue();
    }

    @Test
    @DisplayName("처리 위치만 바뀌면 사전 버전은 유지하고 읽을 때의 변경 번호를 저장 조건으로 보낸다")
    void keepsVersionWhenOnlyCursorChanges() throws IOException {
        var previous = json.readTree("""
            {"_seq_no":12,"_primary_term":2,"_source":{"version":7,"groups":[],"withdrawn":[],"delta":{"schema":3}}}
            """);
        var next = (ObjectNode) previous.required("_source").deepCopy();
        next.withObjectProperty("delta").putObject("productCursor").put("uuid", "products");
        var updated = response("""
            {"result":"updated"}
            """);
        when(client.performRequest(any(Request.class))).thenReturn(updated);

        store.publish(previous, next);

        var write = requests(1).getFirst();
        assertThat(write.getEndpoint()).isEqualTo("/ingredient-alias/_doc/current?if_seq_no=12&if_primary_term=2");
        assertThat(next.path("version").asLong()).isEqualTo(7);
    }

    @Test
    @DisplayName("삭제된 상품은 근거가 없지만 조회에 실패한 레시피가 있으면 갱신을 중단한다")
    void distinguishesDeletedSourcesFromLookupFailures() throws IOException {
        var missing = response("""
            {"docs":[{"found":false}]}
            """);
        var partial = response("""
            {"docs":[{"found":false},{"error":{}}]}
            """);
        when(client.performRequest(any(Request.class))).thenReturn(missing, partial);

        assertThat(store.evidence(List.of("product/1"), "recipe-2").get("product/1")).isEmpty();
        assertThatThrownBy(() -> store.evidence(List.of("product/1", "recipe/USER:2"), "recipe-2"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Unavailable alias source recipe/USER:2");

        var lookup = requests(2).getLast();
        var documents = json.readTree(lookup.getEntity().getContent()).required("docs");
        assertThat(documents.at("/0/_index").asText()).isEqualTo("product");
        assertThat(documents.at("/1/_index").asText()).isEqualTo("recipe-user");
    }

    private ObjectNode dictionaryWithVotes() throws IOException {
        return (ObjectNode) json.readTree("""
            {"groups":[{"votes":[{"names":["계란","달걀"],"votes":[true]}]}],
             "withdrawn":[],"delta":{"schema":3},"reviewPairs":{}}
            """);
    }

    private List<Request> requests(int count) throws IOException {
        var requests = ArgumentCaptor.forClass(Request.class);
        verify(client, times(count)).performRequest(requests.capture());
        return requests.getAllValues();
    }

    private Response response(String body) {
        var response = mock(Response.class);
        when(response.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, 200, ""));
        when(response.getEntity()).thenReturn(new StringEntity(body, ContentType.APPLICATION_JSON));
        return response;
    }
}
