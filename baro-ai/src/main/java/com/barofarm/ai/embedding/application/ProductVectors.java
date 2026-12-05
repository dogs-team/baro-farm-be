package com.barofarm.ai.embedding.application;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** 취향 벡터 계산에 필요한 상품별 임베딩을 한 번에 읽는다. */
public interface ProductVectors {
    Map<UUID, float[]> byIds(Collection<UUID> ids);
}
