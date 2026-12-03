# 용어집 — baro-ai

baro-ai 코드·문서에서 반복해서 쓰는 도메인 용어의 SSOT. 같은 개념을 문서마다 다른 말로 부르지 않기 위해 여기 기준으로 통일한다. 2026-09-04부터 용어를 **작업 단위**(취향 벡터·장바구니 레시피·임베딩 유사도 검색·키워드 검색)별로 묶었고, 다른 모듈이 정하는 전제(이벤트 발행 조건 등)도 baro-ai가 알아야 하는 만큼 함께 실었다.

## 언제 이 문서를 보는가

- 새 문서·스펙을 쓸 때 용어를 통일하고 싶을 때
- 코드의 변수·클래스명이 무슨 개념인지 처음 볼 때
- 포트폴리오·발표에서 한 기능을 어떤 이름으로 부를지 정할 때

## 공통

| 용어 | 의미 | 코드/문서 근거 |
|------|------|-----------------|
| 작업 단위 | baro-ai를 감사·문서·설명하는 기본 단위. 패키지가 아니라 비즈니스 기능 4개 | [`specs/README.md`](../specs/README.md) |
| 이벤트 봉투 (HistoryEnvelope) | `baro-common`이 Kafka로 보내는 `{event, ts, userId, payload}`. `cart-events`·`order-events`의 값 형식(JSON 문자열, 키는 userId) | `HistoryEnvelope`, `HistoryLogWriter` |
| 상태 필터 | 검색·자동완성·벡터 검색이 공통으로 적용하는 `ON_SALE`·`DISCOUNTED`만 노출 조건 | `applyStatusFilter`, `buildBoolQuery` |
| 상품 상태 (ProductStatus) | `ON_SALE`·`DISCOUNTED`·`SOLD_OUT`·`HIDDEN`·`DELETED`. 판매자 수정으로만 바뀌고 재고 0이 자동으로 `SOLD_OUT`을 만들지 않는다 | `baro-shopping` `ProductStatus` |
| 카테고리 코드 | 고객이 같이 찾아볼 상품을 묶는 쇼핑 분류의 코드. 쇼핑 상품과 ES 검색 문서가 같은 하위 카테고리를 참조한다. | [실데이터 적재기](../../scripts/cartrecipe/prepare_catalog.py) |
| dense_vector | Elasticsearch 벡터 필드 타입. baro-ai는 768차원 고정(2026-09-07 이전 1536) | `ProductDocument.vector` |
| 코사인 유사도 | 두 벡터의 방향 유사도(−1~1). 벡터 후보 조회의 정렬 기준 | ES `script_score(cosineSimilarity)` |
| topK | 추천 API가 최종 반환하는 개수. 상세는 이 수만큼 조회하고, 개인화는 더 많은 후보 중에서 고른다(값: [`vector-similarity` 스펙](../specs/vector-similarity/vector-similarity-search.md) 비즈니스 규칙) | `RecommendationController` |
| `X-User-Id` | 레시피 GET·채팅 POST에 필수인 사용자 헤더다. 개인화 GET은 헤더가 있으면 경로 ID와 대조한다. | [클라이언트 전제](platform.md) |
| Sentiment · 베스트 리뷰 | review 도메인(팀원 소유) 용어 — `POSITIVE`/`NEGATIVE`/`MIXED`, 매일 배치로 갱신되는 대표 리뷰 목록 | `Sentiment.java`, `BestReviewListDocument` |

## 취향 벡터 (`taste-vector`)

| 용어 | 의미 | 코드/문서 근거 |
|------|------|-----------------|
| 행동 로그 | 장바구니 변경·주문 확정 1건을 ES에 저장한 문서. 2026-09-09에 두 인덱스를 `user_behavior_logs` 하나로 합쳤다 | `UserBehaviorLogDocument` |
| 프로필 벡터 (취향 벡터) | 행동 로그에 등장한 상품들의 벡터를 행동 비중대로 섞어 길이를 1로 맞춘 768차원 벡터. **저장하지 않고 개인화 추천을 요청받은 자리에서 계산한다**(2026-09-08). 외부 임베딩 API를 부르지 않는다 | `TasteProfile.vector`, `UserProfileEmbeddingService.computeProfile` |
| 행동 비중 | 로그 1건이 취향에 기여하는 정도 = **행동 종류 그 자체**(주문 3·담기 2·수량 변경 1·삭제 0). 곱하는 축이 더 없다 — 경과 시간은 2026-09-06, 수량은 2026-09-07에 뺐다. 값: [`taste-vector` 스펙](../specs/taste-vector/taste-vector-pipeline.md) 비즈니스 규칙 | `calculateEventWeight` |
| 행동 가중치 | 행동 종류별 계수. 주문 확정 > 장바구니 담기 > 수량 변경 순이고, 취소·삭제는 0이다. 장바구니 삭제는 같은 상품의 이전 장바구니 비중까지 지운다(주문 확정 비중은 남는다) | `calculateEventWeight`·`aggregateByProduct` |
| 가중 평균 · L2 정규화 | 상품 벡터를 비중대로 더한 뒤 길이를 1로 맞추는 것. 길이를 맞춰야 상품 벡터와 코사인 유사도로 비교할 수 있다 | `blendIntoProfileVector` |
| 갱신 스킵 게이트 | 비중이 남은 서로 다른 상품이 최소 개수에 못 미치면 프로필을 만들지 않는 조건(값: `taste-vector` 스펙 비즈니스 규칙) | `MIN_PRODUCTS_FOR_EMBEDDING` |
| 경험 상품 | 장바구니·주문 로그를 상품별로 묶었을 때 비중이 남은 상품 ID. 개인화 추천에서 제외한다. 담았다가 뺀 상품은 담기 비중까지 지워져 여기 들어가지 않고 다시 추천될 수 있다. 주문한 상품은 장바구니에서 빼도 남는다 | `TasteProfile.experiencedProductIds` (2026-09-08 이전 이름은 `sourceProductIds`) |
| 취향 벡터 계산 시점 | 개인화 추천 요청 1건마다 그 자리에서 계산한다. 장바구니·주문 이벤트는 행동 로그만 적재하고 계산을 예약하지 않는다(2026-09-08 — 그전에는 이벤트마다 비동기로 미리 만들었다) | `UserProfileEmbeddingService.computeProfile` |
| 주문 확정 시점 | `baro-order`가 `inventory-confirmed`를 받아 `AWAITING_PAYMENT → CONFIRMED`로 바꾸는 순간. `ORDER_CONFIRMED` 이벤트는 여기서만 발행 | `InventoryConfirmedConsumer` |
| 게스트 장바구니 | `X-Session-Key`만 있는 장바구니. userId가 없어 Kafka 이벤트가 발행되지 않는다 | `HistoryLogWriter.sendToKafka` |

## 장바구니 레시피 (`cart-recipe`)

| 용어 | 의미 | 코드/문서 근거 |
|------|------|-----------------|
| 도매 품목 | 이번에 수집한 원본 파일의 `품목` 열. 자료를 추적하고 판매 상품을 쇼핑 카테고리로 분류할 때 참고한다. 추천 요청은 판매명과 쇼핑 카테고리를 읽는다. | [상품·분류 예시](catalog-categories.md) |
| 구매 후보 | 레시피 원문의 부족 재료로 찾은 실제 판매 상품. 모델이 재료 자체를 파는 후보 ID와 판매명·설명의 인용을 반환하고 서버가 대조한다. | [구매 카드 판정](../specs/cart-recipe/cart-product-evidence.md) |
| 보유 재료 | 장바구니 상품의 원판매명 또는 실제 설명에서 확인한 재료. 서버가 상품 ID와 근거 인용을 대조한 뒤 원문 재료표와 연결한다. 수량 충족 여부는 별개다. | `RecipeGrounding` |
| 모델이 만드는 검색어 | 첫 호출은 장바구니 상품을 읽고 요리를 찾을 재료(예: 햇감자 1kg → 감자)를 뽑는다. 원문 선택 후에는 레시피 재료에서 살 상품을 찾을 말(예: 새우젓 1작은술 → 새우젓)을 뽑는다. | [추천 흐름](../features/cart-recipe.md) |
| 레시피 후보 | 사용 가능한 장바구니 재료를 포함한 검색 원문 최대 세 편. 현재 요리에 대한 사실 질문일 때는 해당 원문 한 편을 다시 읽는다. | [레시피 흐름](../features/cart-recipe.md) |
| 부족 재료 | 선택된 원문의 재료와 장바구니의 대조 결과. 보유 여부가 불확실하면 구매 검색을 생략한다. | `RecipeRecommendResponse.ingredientMatches` |
| 장바구니 스냅샷 (CartInfo) | `baro-shopping` `GET /api/v1/carts`가 `ResponseDto`로 감싸 주는 장바구니. 항목 정보는 조회 시점 재조회, 실패 시 한글 폴백 문자열 | `CartClient`, `baro-shopping` `CartItemInfo` |

## 임베딩 유사도 검색 (`vector-similarity`)

| 용어 | 의미 | 코드/문서 근거 |
|------|------|-----------------|
| 상품 벡터 | 상품명을 OpenAI `text-embedding-3-small`로 임베딩한 768차원 벡터. 실패 시 `null` | `ProductEmbeddingService`, `ProductDocument.vector` |
| 후보 규모 | 고르기 전에 ES에서 가져오는 상품 수. 상세는 `topK`, 개인화는 `topK`의 3배다(값: `vector-similarity` 스펙 비즈니스 규칙) | `candidateSize` |
| 카테고리 상한 | 개인화에서 유사도 순서를 지키면서 같은 카테고리를 최대 2개까지만 추천에 담는 규칙. 모자라면 상한을 풀어 개수를 채운다. 2026-09-09 이전에는 max-min 다양화(서로 가장 먼 것을 고르는 greedy)를 썼다 | `VectorRecommendPipeline.selectWithCategorySpread` |
| 개인화 후보 선택 | 사용자 취향 벡터로 검색한 후보에 카테고리 상한을 적용하고 응답으로 변환한다 | `VectorRecommendPipeline.recommend` |
| script_score 벡터 검색 | 필터를 통과한 문서 전부의 코사인을 계산하는 방식. HNSW 근사 검색(native `knn`)을 쓰지 않는다 | `VectorProductSearchService` |

## 키워드 검색 (`keyword-search`)

| 용어 | 의미 | 코드/문서 근거 |
|------|------|-----------------|
| 색인 경로 | `product-events` 수신 → 기존 문서 조회(무엇이 바뀌었나) → 상품명이 바뀌었거나 벡터가 없으면 임베딩 → `product` 저장 | `ProductEventConsumer`, `ProductIndexService.indexProducts`(묶음) |
| 재색인 | 상품을 `baro-shopping`에서 페이지 단위로 다시 읽어 색인하는 관리 작업. 매핑을 바꿔 인덱스를 새로 만든 뒤 채울 때 쓴다. 관리 토큰이 필요하고, 인덱스 삭제·생성은 사람이 한다 | `ProductReindexService`, `POST /api/v1/search/admin/reindex` |
| 상품 이벤트 | `baro-shopping`이 생성·수정·삭제 트랜잭션 커밋 후 발행하는 `PRODUCT_CREATED/UPDATED/DELETED`. 키 없음, 수정은 diff 없이 항상 발행 | `ProductTransactionEventListener`, `ProductEventProducer` |
| 정확 매칭 | `match_phrase` 절(slop·boost: `keyword-search` 스펙) | `applyExactMatch` |
| 일반 매칭 | `match` OR 절(boost: `keyword-search` 스펙) | `applyNormalMatch` |
| 오탈자 매칭 | `productName.word`(띄어쓰기 단위 text) 대상 fuzzy 절. 단어마다 한 글자 오타를 허용한다(길이 조건·boost: `keyword-search` 스펙) | `applyFuzzyMatch` |
| 자동완성 접두어 | `edge_ngram`으로 색인한 상품명 조각. 상품 문서의 `productName.ac` 서브필드에 들어 있고(2026-09-08 통합, 그전에는 별도 인덱스), 조회는 확장 없이 `match`(`operator=and`)로 찾는다(길이 범위: `keyword-search` 스펙) | `autocomplete-analyzer.json`, `ProductDocument.productName`, `ProductAutocompleteService.autocomplete` |
| 자동완성 캐시 | 자동완성 결과를 인스턴스 안에서만 잠시 기억하는 Caffeine 로컬 캐시(크기·TTL: [`keyword-search` 스펙](../specs/keyword-search/product-search-and-autocomplete.md) 비즈니스 규칙) | `CacheConfig`, [`decisions/001`](../decisions/001-autocomplete-caching.md) |

## 예시

- "이 사용자의 **프로필 벡터**로 후보 15개를 뽑고 **카테고리 상한**으로 **topK**=5개를 골랐는데, **경험 상품** 2개는 처음부터 제외됐다."
- "사용자가 양파를 빼 달라고 하면 남은 장바구니 재료가 들어간 원문을 다시 찾아 **레시피 후보**로 제시한다."

## 관련 문서

- [`docs/product/mvp.md`](mvp.md) · [`docs/specs/README.md`](../specs/README.md)
- [`docs/ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md`](../ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md)

## 변경 이력

| 날짜 | 변경 |
|------|------|
| 2026-09-04 | 초안 — 코드베이스에서 실제로 쓰이는 용어 기준으로 작성 |
| 2026-09-04 | 작업 단위별로 재편. 발행 모듈 전제(이벤트 봉투·주문 확정 시점·게스트 장바구니·상품 상태·카테고리) 추가. "메도이드" 정의를 실제 알고리즘(max-min 다양화)으로 정정. 수치는 각 스펙의 "비즈니스 규칙" 표에만 두고 용어집에서는 뺐다(`doc-reviewer` 지적 — SSOT 이중화 방지) |
| 2026-09-05 | "카테고리 일치 보너스" 항목 삭제(두 추천 경로 모두 제거됨). "메도이드" 코드명 병기를 빼고 `MaxMinDiversityService`로 갱신. "추천 공통 경로" 추가 |
| 2026-09-05 | "오탈자 매칭"의 대상 필드를 `productName.word`로, "자동완성 접두어"의 조회 방식을 `match`로 갱신 |
| 2026-09-05 | "판매 기회 보너스"·"후보 점수" 삭제(서버 채점 로직 제거). "후보 원본" 추가 |
| 2026-09-07 | 감사 taste-vector/005 반영 — '수량 가중치'·'상위 결과 상품' 용어 삭제(축·신호 자체가 없어짐), '행동 가중치'·'프로필 갱신 트리거'에서 검색 제거 |
