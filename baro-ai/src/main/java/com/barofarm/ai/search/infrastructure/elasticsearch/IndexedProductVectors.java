package com.barofarm.ai.search.infrastructure.elasticsearch;

import com.barofarm.ai.embedding.application.ProductVectors;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class IndexedProductVectors implements ProductVectors {
    private final ProductSearchRepository products;

    @Override
    public Map<UUID, float[]> byIds(Collection<UUID> ids) {
        Map<UUID, float[]> vectors = new HashMap<>();
        products.findAllById(ids).forEach(product -> {
            if (product.getVector() != null) {
                vectors.put(product.getProductId(), product.getVector());
            }
        });
        return vectors;
    }
}
