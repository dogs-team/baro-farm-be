package com.barofarm.ai.search.infrastructure.elasticsearch;

import com.barofarm.ai.search.domain.ProductDocument;
import java.util.UUID;
import org.springframework.data.elasticsearch.repository.ElasticsearchRepository;

/** 상품 UUID로 product 인덱스의 문서를 읽고, 색인 서비스가 만든 문서를 묶음으로 저장하거나 삭제한다. */
public interface ProductSearchRepository extends ElasticsearchRepository<ProductDocument, UUID> {
}
