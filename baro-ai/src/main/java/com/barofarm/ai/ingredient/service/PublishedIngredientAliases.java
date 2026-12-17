package com.barofarm.ai.ingredient.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.function.Supplier;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Elasticsearch에서 새 별칭 사전을 끝까지 읽은 뒤에만 추천에 쓰는 사전을 교체한다. */
@Component
public final class PublishedIngredientAliases implements Supplier<IngredientAliases> {
    private static final String PRODUCT_PREFIX = "product/";

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Evidence(String name, String sourceId, String text, String context, String quote, String form) { }
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Group(List<String> names, List<String> deferredProducts, List<Evidence> evidence) { }
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Snapshot(long version, int policySchema, List<Group> groups) {
        private boolean requiresProductEvidence() {
            return policySchema < 3;
        }
    }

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

    /** 더 높은 버전의 사전만 적용한다. 게시된 문서가 없으면 현재 사전을 그대로 사용한다. */
    public void refresh() {
        try {
            var snapshot = read("delta,withdrawn,reviewPairs,groups.evidence,groups.votes,groups.reasons");
            if (snapshot.version() <= 0 || snapshot.groups() == null) {
                throw new IllegalArgumentException("Incomplete dictionary snapshot");
            }
            if (current != null && snapshot.version() <= current.version()) {
                return;
            }

            if (snapshot.requiresProductEvidence()) {
                // 예전 사전은 같은 재료라도 상품마다 별칭 허용 여부가 달라 상품명과 인용 문구까지 다시 읽는다.
                snapshot = read("delta,withdrawn,reviewPairs,groups.reasons,groups.votes");
            }
            current = toAliases(snapshot);
        } catch (ResponseException failure) {
            // 서버가 처음 기동될 때는 아직 사전이 게시되지 않았을 수 있다.
            if (failure.getResponse().getStatusLine().getStatusCode() != 404) {
                throw new UncheckedIOException(failure);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private IngredientAliases toAliases(Snapshot snapshot) {
        var namesByGroup = new ArrayList<List<String>>();
        var deferredProductIds = new HashSet<String>();
        var proofsByProductId = new HashMap<String, IngredientAliases.ProductProof>();
        for (Group group : snapshot.groups()) {
            namesByGroup.add(group.names());
            if (group.deferredProducts() != null) {
                deferredProductIds.addAll(group.deferredProducts());
            }
            if (group.evidence() == null) {
                continue;
            }
            for (Evidence evidence : group.evidence()) {
                if (evidence.sourceId().startsWith(PRODUCT_PREFIX)) {
                    String productId = evidence.sourceId().substring(PRODUCT_PREFIX.length());
                    var proof = new IngredientAliases.ProductProof(evidence.name(), evidence.text(),
                        evidence.context(), evidence.quote(), evidence.form());
                    proofsByProductId.put(productId, proof);
                }
            }
        }
        return IngredientAliases.published(snapshot.version(), snapshot.policySchema(),
            namesByGroup, deferredProductIds, proofsByProductId);
    }

    private Snapshot read(String excludes) throws IOException {
        var request = new Request("GET", "/ingredient-alias/_source/current");
        request.addParameter("_source_excludes", excludes);
        try (var body = client.performRequest(request).getEntity().getContent()) {
            return mapper.readValue(body, Snapshot.class);
        }
    }

    /** 사전 사용이 켜진 상태에서 아직 한 번도 읽지 못했다면 별칭이 없다고 가정하지 않고 실패를 알린다. */
    @Override
    public IngredientAliases get() {
        var snapshot = current;
        if (snapshot == null) {
            throw new IllegalStateException("No published ingredient dictionary available");
        }
        return snapshot;
    }
}
