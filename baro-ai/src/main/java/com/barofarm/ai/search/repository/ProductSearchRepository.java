package com.barofarm.ai.search.repository;

import com.barofarm.ai.search.document.ProductDocument;
import java.util.UUID;
import org.springframework.data.elasticsearch.repository.ElasticsearchRepository;

/** 상품 ID로 색인 문서를 읽고 저장하거나 삭제한다. 검색 조건을 조합한 조회는 {@link ProductQueryRepository}가 맡는다. */
public interface ProductSearchRepository extends ElasticsearchRepository<ProductDocument, UUID> {
}
