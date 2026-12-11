package com.barofarm.ai.ingredient.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.util.List;
import java.util.function.Supplier;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 완전히 읽은 게시본만 교체한다. 활성화 후 첫 적재 실패는 추천 API의 upstream 오류로 전달된다. */
@Component
public final class PublishedIngredientAliases implements Supplier<IngredientAliases> {
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private record Evidence(String name, String sourceId, String text, String context, String quote, String form) { }
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private record Group(List<String> names, List<String> deferredProducts, List<Evidence> evidence) { }
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private record Snapshot(long version, int policySchema, List<Group> groups) { }

    private final RestClient client;
    private final ObjectMapper mapper;
    private final boolean enabled;
    private volatile IngredientAliases current;

    public PublishedIngredientAliases(RestClient client, ObjectMapper mapper,
            @Value("${baro.recipe.ingredient-alias.enabled:false}") boolean enabled) {
        this.client = client;
        this.mapper = mapper;
        this.enabled = enabled;
    }

    @PostConstruct
    void start() {
        if (!enabled) {
            current = IngredientAliases.EMPTY;
        }
    }

    public void refresh() {
        try {
            var snapshot = read("delta,withdrawn,reviewPairs,groups.evidence,groups.votes,groups.reasons");
            if (snapshot.version() <= 0 || snapshot.groups() == null) {
                throw new IllegalArgumentException("Incomplete dictionary snapshot");
            }
            if (current == null || snapshot.version() > current.version()) {
                if (snapshot.policySchema() < 3) {
                    snapshot = read("delta,withdrawn,reviewPairs,groups.reasons,groups.votes");
                }
                var approved = new java.util.HashMap<String, IngredientAliases.ProductProof>();
                for (var group : snapshot.groups()) {
                    if (group.evidence() != null) {
                        group.evidence().stream().filter(e -> e.sourceId().startsWith("product/")).forEach(e ->
                            approved.put(e.sourceId().substring("product/".length()),
                                new IngredientAliases.ProductProof(e.name(), e.text(), e.context(),
                                    e.quote(), e.form())));
                    }
                }
                current = IngredientAliases.published(snapshot.version(), snapshot.policySchema(),
                    snapshot.groups().stream().map(Group::names).toList(),
                    snapshot.groups().stream().filter(g -> g.deferredProducts() != null)
                        .flatMap(g -> g.deferredProducts().stream()).collect(java.util.stream.Collectors.toSet()),
                    approved);
            }
        } catch (org.elasticsearch.client.ResponseException failure) {
            if (failure.getResponse().getStatusLine().getStatusCode() != 404) {
                throw new java.io.UncheckedIOException(failure);
            }
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    private Snapshot read(String excludes) throws IOException {
        var request = new Request("GET", "/ingredient-alias/_source/current");
        request.addParameter("_source_excludes", excludes);
        try (var body = client.performRequest(request).getEntity().getContent()) {
            return mapper.readValue(body, Snapshot.class);
        }
    }

    @Override
    public IngredientAliases get() {
        var snapshot = current;
        if (snapshot == null) {
            throw new IllegalStateException("No published ingredient dictionary available");
        }
        return snapshot;
    }
}
