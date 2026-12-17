package com.barofarm.ai.search.service;

import com.barofarm.ai.search.client.QueryEmbeddingClient;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductSearchRequest;
import com.barofarm.ai.search.dto.ProductSummaryResponse;
import com.barofarm.ai.search.repository.ProductQueryRepository;
import com.barofarm.dto.CustomPage;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;

/** 상품명 검색과 의미 기반 검색에서 각각 얻은 순위를 합쳐 한 페이지의 상품을 반환한다. */
@Component
@ConditionalOnProperty(name = "baro.search.hybrid.enabled", havingValue = "true")
class HybridSearchService {
    /** 순위에 60을 더하면 1위와 2위의 점수 차이가 작아져 두 검색에 모두 나온 상품이 유리해진다. */
    private static final int RANK_CONSTANT = 60;
    private final ProductQueryRepository repository;
    private final QueryEmbeddingClient embeddings;
    private final MeterRegistry metrics;
    private final String sourceHash;

    HybridSearchService(ProductQueryRepository repository, QueryEmbeddingClient embeddings,
                        MeterRegistry metrics, @Value("${baro.search.hybrid.source-hash}") String sourceHash) {
        this.repository = repository;
        this.embeddings = embeddings;
        this.metrics = metrics;
        this.sourceHash = sourceHash;
    }

    /** 벡터를 얻거나 조회할 수 없으면 호출자가 상품명 검색만 수행하도록 빈 결과를 반환한다. */
    Optional<CustomPage<ProductSummaryResponse>> search(ProductSearchRequest request, Pageable page) {
        List<ProductDocument> vectorResults;
        try {
            if (!repository.usesEmbeddingModel(QueryEmbeddingClient.MODEL)) {
                return fallback("index_model");
            }
            var vector = embeddings.embed(request.keyword());
            vectorResults = repository.vectorCandidates(request, vector, sourceHash);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return fallback("interrupted");
        } catch (IOException ex) {
            return fallback("embedding");
        } catch (org.springframework.dao.DataAccessException ex) {
            return fallback("vector_search");
        }
        var keywordResults = repository.keywordCandidates(request);
        var rankedProducts = fuse(keywordResults, vectorResults);
        return Optional.of(requestedPage(rankedProducts, page));
    }

    private CustomPage<ProductSummaryResponse> requestedPage(List<ProductSummaryResponse> products, Pageable page) {
        int total = products.size();
        int start = (int) Math.min(page.getOffset(), total);
        int end = Math.min(start + page.getPageSize(), total);
        return CustomPage.of(total, products.subList(start, end), page);
    }

    private Optional<CustomPage<ProductSummaryResponse>> fallback(String reason) {
        metrics.counter("baro.search.hybrid.fallback", "reason", reason).increment();
        return Optional.empty();
    }

    /** 상품명 일치 점수와 의미 유사도는 단위가 달라 각 검색에서 몇 위였는지로 점수를 다시 매긴다. */
    static List<ProductSummaryResponse> fuse(
        List<ProductDocument> keywordResults, List<ProductDocument> vectorResults
    ) {
        Map<UUID, Double> scores = new HashMap<>();
        Map<UUID, ProductDocument> products = new HashMap<>();

        // 같은 상품이 두 번 나오면 상품명 검색에서 읽은 정보를 표시하고 점수는 양쪽 모두 더한다.
        addRankScores(keywordResults, products, scores);
        addRankScores(vectorResults, products, scores);

        // 동점 상품의 순서가 바뀌면 다음 페이지에서 이미 본 상품이 다시 나올 수 있다.
        Comparator<ProductDocument> ranking = Comparator
            .comparingDouble((ProductDocument product) -> scores.get(product.getProductId()))
            .reversed()
            .thenComparing(product -> product.getProductId().toString());
        return products.values().stream()
            .sorted(ranking)
            .map(ProductSummaryResponse::from)
            .toList();
    }

    private static void addRankScores(List<ProductDocument> results, Map<UUID, ProductDocument> products,
                                      Map<UUID, Double> scores) {
        for (int index = 0; index < results.size(); index++) {
            ProductDocument product = results.get(index);
            UUID productId = product.getProductId();
            products.putIfAbsent(productId, product);

            int rank = index + 1;
            double score = 1.0 / (RANK_CONSTANT + rank);
            scores.merge(productId, score, Double::sum);
        }
    }
}
