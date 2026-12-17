package com.barofarm.ai.ingredient.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.HttpVersion;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.message.BasicStatusLine;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PublishedIngredientAliasesTest {
    private final RestClient client = mock(RestClient.class);
    private final PublishedIngredientAliases aliases = new PublishedIngredientAliases(client, new ObjectMapper(), true);

    @Test
    @DisplayName("같은 버전의 사전은 다시 적용하지 않고 새 버전 검증에 실패해도 기존 사전을 유지한다")
    void keepsCurrentDictionaryUntilReplacementIsValid() throws Exception {
        var first = response("""
            {"version":1,"policySchema":3,"groups":[{"names":["계란","달걀"]}]}
            """);
        var unchanged = response("""
            {"version":1,"policySchema":2,"groups":[]}
            """);
        var invalid = response("""
            {"version":2,"policySchema":3,"groups":[{"names":["감자"]}]}
            """);
        when(client.performRequest(any(Request.class))).thenReturn(first, unchanged, invalid);

        aliases.refresh();
        var original = aliases.get();
        assertThat(original.matches("계란", "달걀")).isTrue();

        aliases.refresh();
        assertThat(aliases.get()).isSameAs(original);

        assertThatThrownBy(aliases::refresh).isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Incomplete ingredient group");
        assertThat(aliases.get()).isSameAs(original);
        verify(client, times(3)).performRequest(any(Request.class));
    }

    @Test
    @DisplayName("구형 사전은 상품별 근거를 추가 조회하고 레시피 인용은 상품 근거로 쓰지 않는다")
    void readsProductEvidenceForOlderSchema() throws Exception {
        var summary = response("""
            {"version":1,"policySchema":2,"groups":[{"names":["계란","달걀"]}]}
            """);
        var details = response("""
            {"version":1,"policySchema":2,"groups":[{
              "names":["계란","달걀"],"deferredProducts":["2"],"evidence":[
                {"sourceId":"product/1","name":"달걀","text":"달걀 6구","context":"알","quote":"달걀","form":"RAW"},
                {"sourceId":"recipe/1","name":"계란","text":"계란 한 알"}
              ]
            }]}
            """);
        when(client.performRequest(any(Request.class))).thenReturn(summary, details);

        aliases.refresh();

        var requests = ArgumentCaptor.forClass(Request.class);
        verify(client, times(2)).performRequest(requests.capture());
        var reads = requests.getAllValues();
        assertThat(reads.getFirst().getParameters().get("_source_excludes")).contains("groups.evidence");
        assertThat(reads.getLast().getParameters().get("_source_excludes")).doesNotContain("groups.evidence");
        var proof = new IngredientAliases.ProductProof("달걀", "달걀 6구", "알", "달걀", "RAW");
        assertThat(aliases.get().productConfirmed("계란", "1", "달걀", proof)).isTrue();
        assertThat(aliases.get().productConfirmed("달걀", "2", "달걀", proof)).isFalse();
    }

    @Test
    @DisplayName("이전 버전은 무시하고 새 버전에서 빠진 별칭은 더 이상 사용하지 않는다")
    void replacesOnlyWithNewerDictionary() throws Exception {
        var current = response("""
            {"version":2,"policySchema":3,"groups":[{"names":["계란","달걀"]}]}
            """);
        var older = response("""
            {"version":1,"policySchema":3,"groups":[]}
            """);
        var newer = response("""
            {"version":3,"policySchema":3,"groups":[{"names":["고구마순","고구마줄기"]}]}
            """);
        when(client.performRequest(any(Request.class))).thenReturn(current, older, newer);

        aliases.refresh();
        aliases.refresh();
        assertThat(aliases.get().version()).isEqualTo(2);
        assertThat(aliases.get().matches("계란", "달걀")).isTrue();

        aliases.refresh();
        assertThat(aliases.get().version()).isEqualTo(3);
        assertThat(aliases.get().matches("계란", "달걀")).isFalse();
        assertThat(aliases.get().matches("고구마순", "고구마줄기")).isTrue();
    }

    @Test
    @DisplayName("사전 조회가 404이면 처음에는 추천에 쓸 사전이 없고 게시 후에는 마지막 사전을 유지한다")
    void keepsLastPublishedDictionaryOnNotFound() throws Exception {
        var missing = mock(ResponseException.class);
        var notFound = mock(Response.class);
        when(notFound.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, 404, "Not Found"));
        when(missing.getResponse()).thenReturn(notFound);
        var published = response("""
            {"version":1,"policySchema":3,"groups":[{"names":["계란","달걀"]}]}
            """);
        when(client.performRequest(any(Request.class))).thenThrow(missing).thenReturn(published).thenThrow(missing);

        aliases.refresh();
        assertThatThrownBy(aliases::get).isInstanceOf(IllegalStateException.class);

        aliases.refresh();
        var original = aliases.get();
        aliases.refresh();
        assertThat(aliases.get()).isSameAs(original);
    }

    private Response response(String json) {
        var response = mock(Response.class);
        when(response.getEntity()).thenReturn(new StringEntity(json, ContentType.APPLICATION_JSON));
        return response;
    }
}
