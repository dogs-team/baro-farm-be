# Elasticsearch 인덱스 매핑

`baro-ai`가 만들고 읽는 Elasticsearch 인덱스의 매핑·analyzer·연결 설정을 코드 기준으로 적은 참조 문서다. **매핑의 SSOT는 각 `@Document` 클래스**이고 이 문서는 그것을 한 자리에 옮겨 적은 것이다 — 어긋나면 코드가 맞다. 쿼리가 어떻게 조립되는지, 색인·추천 흐름이 어떻게 도는지는 여기 두지 않고 각 작업 단위 스펙이 담당한다(아래 "흐름·쿼리는 어디에").

## 언제 이 문서를 보는가

- 어떤 인덱스에 어떤 필드가 어떤 타입으로 있는지 확인할 때
- 필드·차원·analyzer를 바꾸기 전에 영향 범위(재색인 필요 여부)를 볼 때
- 인덱스 이름이 코드 어디에서 정해지는지 찾을 때

## 인덱스 목록

| 인덱스 | 매핑 클래스 | 무엇 | 만드는 곳 |
|--------|-------------|------|-----------|
| `product` | `search.domain.ProductDocument` | 상품 검색·자동완성·유사 상품·개인화·구매 카드. 자동완성은 상품명 서브필드를 사용한다. | 상품 이벤트 색인과 도매 적재기 |
| `similar-product-catalog` | `product`와 같은 매핑 | 도매 상품 중 대표 행 번호와 판매 상태를 필터링한 로컬 읽기 별칭. 같은 상품 벡터를 공유한다. | [대표 목록 생성기](../scripts/cartrecipe/prepare_similar_catalog.py) |
| `recipe` | `recommend.domain.RecipeSource` | 재료표·단계에서 검색할 수 있는 공개 레시피 원문 | 원본 MySQL 적재 도구가 검증한 스냅샷에 별칭을 연결한다. |
| `user_behavior_logs` | `log.domain.UserBehaviorLogDocument` | 장바구니·주문 행동 로그(2026-09-09에 두 인덱스를 하나로 합침) | `CartEventConsumer`·`OrderEventConsumer` |
| `review_event` · `product_review_summary` · `product_best_review_index` | `review.*` | 리뷰 감정 분석·요약 — **팀원 소유**, 이 문서에서 다루지 않는다 | `review` 패키지 |

`user_profile_embeddings` 인덱스는 더 이상 없다 — 취향 벡터는 2026-09-08부터 저장하지 않고 개인화 추천 요청 안에서 계산해 쓰고 버린다([`audits/taste-vector/refactor-log.md`](audits/taste-vector/refactor-log.md) 2026-09-08). 클러스터에 남은 옛 인덱스는 삭제 대상이다([`audits/open-items.md`](audits/open-items.md) A절).

상품의 `normalizedIngredientName`은 정확 일치 검색용 이름이다. 레시피의 `ingredientKeys`와 `stepIngredientKeys`는 각각 재료표와 조리 단계에서 추출한 검색명을 담는 `keyword` 배열이다. `ingredientEvidence`는 재료표 인용별 검색명과 형태를, `stepIngredientEvidence`는 단계 번호와 인용·검색명을 담는다. [정규화 계약](specs/cart-recipe/product-ingredient-search.md)

## `product`

| 필드 | 타입 | 비고 |
|------|------|------|
| `productId` | `@Id`, `keyword` (UUID) | 같은 재료의 구매 카드 정렬에 쓴다. |
| `productName` | `text`, `nori` | 형태소 검색. 아래 서브필드 둘을 갖는다 |
| `productName.word` | `text`, `standard` | 오탈자 보정(`fuzzy`) — 띄어쓰기 단위 토큰 |
| `productName.ac` | 색인 `autocomplete_analyzer`(edge_ngram 1~20자) / 조회 `standard` | 자동완성 접두어 |
| `productCategoryId` · `productCategoryCode` · `productCategoryName` | `keyword` | 쇼핑 DB에서 상품이 연결된 하위 카테고리의 ID·코드·이름을 쓴다. 원본 자료의 품목은 수집 파일·원본 DB에서 추적한다. [적재기](../scripts/cartrecipe/prepare_catalog.py) |
| `productCategoryPathCodes` · `productShelfCode` | `keyword` 배열 · `keyword` | 상위 매대 탐색 경로와 개인화 추천의 다양성 기준을 저장한다. |
| `normalizedIngredientName` · `ingredientNormalization` | `keyword` · 객체 | 상품 색인 시 판매명·매대로 추출한 조리용 재료명과 그 근거(버전·이름·판매명 인용·가공 형태)다. 검색명을 확인할 수 없으면 `keyword`는 비워 둔다. |
| `categoryResolved` | `boolean` | 쇼핑 상품의 매대 배정 여부다. |
| `price` | `long` | |
| `status` | `keyword` | 구매 가능 상태는 `ProductDocument.PURCHASABLE_STATUSES`(`ON_SALE`·`DISCOUNTED`) |
| `updatedAt` | `date` | 이벤트가 실어 보낸 값(발행 시각). 정렬 2순위 |
| `description` | `text`, 색인 제외 | 쇼핑 서비스에서 받은 설명을 보관한다. 장바구니 레시피 모델 입력에서는 제외한다. 도매 파일의 등록 행 번호는 설명으로 보내지 않는다. |
| `sourceHash`, `sourceRow` | `keyword`, `integer` | 수집 스냅샷과 원본 행 번호. 원상품명은 원본에 적힌 그대로 저장한다. |
| `vector` | `dense_vector`, `dims=768` | OpenAI `text-embedding-3-small`을 사용한다. 로컬 Docker는 물리 인덱스 `product`를 읽는다. |

analyzer 설정은 `src/main/resources/settings/autocomplete-analyzer.json`(`ProductDocument`의 `@Setting`이 가리킨다): `edge_ngram_tokenizer`(`min_gram=1`, `max_gram=20`, `token_chars` letter·digit) + `lowercase`.

2026-12-03 로컬 도매 카탈로그의 대표 상품 21,261건에 OpenAI 벡터가 각각 한 개씩 있는 것을 확인했다. 상품명 중복을 정리할 때 선택한 원본 행 번호도 보존한다. `similar-product-catalog`는 같은 물리 인덱스에 필터를 적용한 읽기 별칭이다. [대표 CSV](../data/recommendations/wholesale-products.csv) · [벡터 검색](../src/main/java/com/barofarm/ai/search/application/VectorProductSearchService.java)

벡터가 없는 상품도 일반 검색과 장바구니 레시피에 사용할 수 있다. 상세·개인화의 벡터 검색은 `exists(vector)`인 문서로 제한한다.

## `recipe`

공개 원문 ID와 출처는 `keyword`, 제목·재료표·조리 단계는 Nori `text`로 색인한다. 실제 장바구니 재료 하나 이상이 재료표와 맞아야 후보가 되고, 필수 재료는 별도 필터로 적용한다. 제외할 재료가 재료표나 조리 단계에 있으면 후보에서 뺀다. 같은 원본 스냅샷을 다시 적재하면 동일한 문서 ID가 유지된다. 형식 검사에서 제외한 원문도 MySQL에서 다시 찾아볼 수 있다. [색인 매핑과 게시](../scripts/cartrecipe/import_source.py) · [검색 조건](../src/main/java/com/barofarm/ai/recommend/infrastructure/elasticsearch/RecipeSourceSearch.java)

ES의 정확 일치는 저장된 두 키의 글자가 같다는 뜻이다. 한쪽 추출값이 빠지거나 다른 이름이 붙으면 검색할 수 있다 해도 후보를 놓친다. 원문 인용과 상품 판매명을 재검토해 추출 누락과 검색 오매칭을 구분한다.

## `user_behavior_logs`

| 필드 | 타입 | 비고 |
|------|------|------|
| `id` | `@Id` | `{도메인}-{파티션}-{오프셋}` — 도메인 접두어가 없으면 두 토픽의 같은 번호가 서로를 덮어쓴다 |
| `userId` · `productId` | `keyword` (UUID) | |
| `productName` | `text`, `nori` | |
| `eventType` | `keyword` | 발행 측 `HistoryEventType` enum 그대로 |
| `occurredAt` | `date` | 30일 조회 창·최신순 정렬 기준 |

`quantity`·`categoryCode`는 2026-09-07에 뺐다 — 저장만 되고 읽는 곳이 없었다.

## 연결 설정

`application.yml`의 `spring.elasticsearch.*`만으로 구성한다(별도 설정 클래스 없음 — 2026-09-05 `ElasticsearchConfig` 삭제). 기본 URI `http://elasticsearch:9200`, connect timeout 1초, socket timeout 3초(2026-09-09에 30초에서 낮췄다). Spring AI VectorStore 추상화는 쓰지 않는다 — Spring Data Elasticsearch + `NativeQuery` 직접 조립이고, 별도 벡터 DB 연동도 없다.

## 흐름·쿼리는 어디에

| 무엇 | 문서 |
|------|------|
| 키워드 검색 쿼리(should 3종·필터·정렬), 자동완성 조회, 상품 이벤트 색인 순서, 재색인 | [`specs/keyword-search/product-search-and-autocomplete.md`](specs/keyword-search/product-search-and-autocomplete.md) |
| 벡터 검색(`script_score`), 상세의 유사도순 `topK` 조회, 개인화의 카테고리 상한 | [`specs/vector-similarity/vector-similarity-search.md`](specs/vector-similarity/vector-similarity-search.md) |
| 행동 로그 → 취향 벡터 계산 규칙 | [`specs/taste-vector/taste-vector-pipeline.md`](specs/taste-vector/taste-vector-pipeline.md) · 예시 [`EMBEDDING_EXAMPLE.md`](EMBEDDING_EXAMPLE.md) |
| 장바구니와 원문의 재료명으로 최대 3편을 찾고 원문 한 편을 선택한다. 부족 재료의 구매 후보도 상품에 저장된 이름으로 검색한다. | [장바구니 추천 계약](specs/cart-recipe/product-ingredient-search.md) |

## 관련 코드

- 상품 스키마: `src/main/java/com/barofarm/ai/search/domain/ProductDocument.java`
- 행동 로그 스키마: `src/main/java/com/barofarm/ai/log/domain/UserBehaviorLogDocument.java`
- 질의 조립: `src/main/java/com/barofarm/ai/search/infrastructure/elasticsearch/ProductQueryFactory.java`
- 검색·벡터 검색: `search/application/ProductSearchService.java` · `VectorProductSearchService.java` · 자동완성: `ProductAutocompleteService.java`
- 색인·재색인: `search/application/ProductIndexService.java` · `ProductReindexService.java`
- 상품 임베딩: `embedding/application/ProductEmbeddingService.java` · 취향 벡터: `embedding/application/UserProfileEmbeddingService.java`
- 설정: `src/main/resources/application.yml` · `settings/autocomplete-analyzer.json`

## 관련 문서

- [`specs/README.md`](specs/README.md) — 작업 단위 ↔ 코드 매핑
- [`product/glossary.md`](product/glossary.md) — 용어
