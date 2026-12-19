# 키워드 검색·자동완성

상품 이벤트로 생성한 `product` 문서를 상품 검색·자동완성·추천이 함께 읽는다. 장바구니 레시피에는 상품 색인 시 판매명과 상품 분류명을 참고해 추출한 재료명을 사용한다. [재료명 색인 계약](../cart-recipe/product-ingredient-search.md)

> 상태: Implemented (2026-09-04 코드 기준 역작성, 발행 모듈 포함)
> MVP: In scope
> 관련 BR: N/A

## 언제 이 문서를 보는가

- 상품이 검색에 안 나올 때 색인 경로의 어느 단계가 원인인지 좁힐 때
- 검색 점수(정확·일반·오탈자)와 자동완성 규칙의 현재 값을 확인할 때
- 상품 이벤트가 언제 발행되고 무엇을 담는지 확인할 때

## 목표

상품 변경이 곧바로 검색에 반영되고, 키워드로 판매 중인 상품을 관련도 순으로 찾으며, 두 글자부터 자동완성을 보여준다.

## 배경

상품 조회는 Elasticsearch, 판매 상품의 원본은 쇼핑 MySQL을 사용한다. 로컬 도매 적재기는 공개 자료를 별도 원본 MySQL에 보존하고 쇼핑 상품과 검색 문서를 연결한다. 일반 상품 변경은 `product-events`를 통해 색인한다. [도매 상품 적재기](../../../scripts/data_setup/prepare_catalog.py)

## 용어

| 용어 | 뜻 | 상세 |
|------|-----|------|
| 색인 경로 | `product-events` 수신부터 `product` 저장까지 | `ProductEventConsumer` → `ProductIndexService.indexProducts` |
| 정확·일반·오탈자 매칭 | `match_phrase` · `match`(단어 하나 이상 일치) · fuzzy 세 `should` 절(boost·조건은 아래 비즈니스 규칙) | `ProductQueryFactory` |
| 단어 서브필드 | 상품명을 띄어쓰기 단위로 토큰화한 `productName.word`. 오탈자 매칭 전용이며 형태소 분석기 결과에 좌우되지 않는다 | `ProductDocument` |
| 상태 필터 | `ON_SALE`·`DISCOUNTED`만 노출 | 검색·자동완성 공통 |
| 자동완성 접두어 | `edge_ngram`으로 색인한 상품명 조각(길이 범위는 아래 비즈니스 규칙). 조회는 확장 없이 입력한 말 그대로 찾는다 | `settings/autocomplete-analyzer.json` |

## 흐름

| 단계 | 어디서 | 무엇을 | 근거 |
|------|--------|--------|------|
| 1. 상품 이벤트 발행 | `baro-shopping` `ProductService.createProduct`·`updateProduct`·`deleteProduct` | 트랜잭션 **커밋 후**(`AFTER_COMMIT`) `product-events`에 발행. 키 없음, 값은 `ProductEvent{type, data}` JSON(타입 헤더 없음). `updatedAt`은 트랜잭션 안에서 이벤트 스냅샷을 만든 시각 | `ProductEvent.from`, `ProductTransactionEventListener`, `ProductEventProducer.send` |
| 2. 소비 | `ProductEventConsumer` | 기본 그룹 `ai-service`가 생성·수정 요청을 모아 저장한다. 삭제 이벤트를 받으면 앞선 요청을 먼저 저장한다. 일괄 저장에 실패하면 묶음의 첫 위치를, 삭제에 실패하면 삭제 이벤트의 위치를 `BatchListenerFailedException`에 담아 알린다. | [`KafkaConsumerConfig.java`](../../../src/main/java/com/barofarm/ai/config/KafkaConsumerConfig.java), [`ProductEventConsumer.java`](../../../src/main/java/com/barofarm/ai/search/consumer/ProductEventConsumer.java) |
| 3. 색인 | `ProductIndexService.indexProducts` | 기존 문서를 일괄 조회한다. 기존 벡터는 보존한다. 새 상품에는 벡터를 생성하지 않는다. 판매명이 같으면 도매 자료의 출처를 보존한다. 이전 재료명을 재사용하려면 분류 코드와 이름도 같고 추출 규칙 버전이 현재 버전과 일치해야 한다. 기존 문서 조회에 실패하면 저장 전에 중단한다. | [상품 색인](../../../src/main/java/com/barofarm/ai/search/service/ProductIndexService.java) |
| 4. 삭제 | `ProductIndexService.deleteProduct` | `product` 인덱스에서 삭제(2026-09-08 자동완성 인덱스 통합 후 한 곳이다) | 동일 |
| 5. 검색 | `GET /api/v1/search` | 기본 키워드 검색은 페이징 파라미터 검증 → `bool` 쿼리(should 3 + filter) → `_score desc, updatedAt desc` → 벡터를 뺀 `_source`만 받아 `CustomPage`. **조회만 하고 아무것도 기록하지 않는다** — 2026-09-07까지는 검색 로그를 남겼으나 검색이 취향 신호에서 빠지며 제거됐다 | [`ProductSearchService.java`](../../../src/main/java/com/barofarm/ai/search/service/ProductSearchService.java) |
| 6. 자동완성 | `GET /api/v1/search/autocomplete` (`ProductAutocompleteService`) | `size` 검증 → 2글자 미만 빈 배열 → Caffeine 캐시(키 `query-size`, 1,000개·5분) → `product` 인덱스의 `productName.ac`에 `match`(`operator=and`) + 상태 필터 | `ProductAutocompleteService.autocomplete` |

## API / 인터페이스

| Method | Path | 인증 | 설명 |
|--------|------|------|------|
| `GET` | `/api/v1/search` | 없음(사용자 식별 안 함) | `q`·`categories[]`·`priceMin`·`priceMax`·`page`(0)·`size`(10). `q`가 없으면 필터만으로 검색 |
| `GET` | `/api/v1/search/autocomplete` | 없음 | `q`(필수)·`size`(5) |
| `POST` | `/api/v1/search/admin/reindex` | `X-Admin-Token` 헤더(`BARO_AI_ADMIN_TOKEN`). 토큰이 설정되지 않았거나 다르면 403 `ADMIN_TOKEN_INVALID` | **한 요청에 한 페이지**만 재색인한다(2026-09-09 신설, [`ProductReindexController.java`](../../../src/main/java/com/barofarm/ai/search/controller/ProductReindexController.java)). `page`(기본 0)·`size`(기본 20, 1~100) 쿼리를 받고 `ReindexPageResult{page, indexed, totalProducts, hasNext}`를 돌려준다 — 호출자가 `hasNext`가 false가 될 때까지 반복한다. 이미 진행 중이면 409 |

세 API 모두 응답을 `ResponseDto<…>`로 감싼다.

### 에러

범위를 벗어난 페이징 파라미터는 400으로 끊는다. 그전에는 `size=0`이 Spring 영문 메시지로, `page=1000&size=10`이 500으로 나갔다.

| 코드 | HTTP | 조건 |
|------|------|------|
| `INVALID_PAGE` | 400 | 상품 검색에서 `page < 0` |
| `INVALID_PAGE_SIZE` | 400 | 상품 검색과 재색인에서 `size`가 1~100 범위를 벗어나거나 재색인에서 `page < 0` |
| `PAGE_RANGE_EXCEEDED` | 400 | `(page + 1) × size > 10,000` (Elasticsearch `index.max_result_window`) |
| `INVALID_AUTOCOMPLETE_SIZE` | 400 | 자동완성 `size < 1` 또는 `size > 20` |
| `ADMIN_TOKEN_INVALID` | 403 | 재색인 요청의 `X-Admin-Token`이 없거나 다름 |
| `REINDEX_ALREADY_RUNNING` | 409 | 재색인이 이미 진행 중 |

SSOT: `search/exception/SearchErrorCode.java`

## 데이터 모델

매핑 SSOT는 [`ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md`](../../ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md)다.

| 인덱스 | 문서 | 이 단위가 읽는 필드 | 비고 |
|--------|------|---------------------|------|
| `product` | `ProductDocument` | `productName`(nori) · `productName.word`(standard) · `productCategoryCode` · `productCategoryPathCodes` · `price` · `status` · `updatedAt` | `vector`·`normalizedIngredientName`도 같은 문서에 있지만 검색 응답 조회는 `_source`에서 `vector`를 제외한다 |

## 비즈니스 규칙

### 쇼핑 서비스의 상품 이벤트 발행

| 규칙 | 값 | 근거 |
|------|-----|------|
| 이벤트 종류 | `PRODUCT_CREATED`·`PRODUCT_UPDATED`·`PRODUCT_DELETED` | `ProductEvent.ProductEventType` |
| 발행 조건 | 판매자의 생성·수정·삭제 API. 수정은 필드 diff 없이 **항상** UPDATED 발행(상태만 바뀌어도, 아무것도 안 바뀌어도) | `Product.update` 전 필드 대입 |
| 재고 변경 | 재고 수량 변경·주문에 의한 차감은 **이벤트 없음** | `InventoryService`에 발행 코드 0건 |
| 상품 상태 | `ON_SALE`·`DISCOUNTED`·`SOLD_OUT`·`HIDDEN`·`DELETED`. 생성 시 `ON_SALE` 고정, 이후 판매자 수정으로만 변경. **재고가 0이어도 `SOLD_OUT`으로 자동 전환하지 않음** | `ProductStatus`, `ProductService.java:90` |
| 페이로드 | `productId` · `productName` · `productCategoryId` · `productCategoryCode` · `productCategoryName` · `price` · `status` · `updatedAt` · `productCategoryPathCodes` · `productShelfCode` · `categoryResolved` | `ProductEventData` |
| 순서 | 키 없이 발행 → 같은 상품의 이벤트 순서 미보장 | `ProductEventProducer.java:26` |
| 토픽 생성 | 선언적 생성 없음(자동 생성 의존). 파티션 수 `[미정]` | `k8s/infra/kafka/`·`docker-compose.data.yml` |

### 수신·색인·조회 측 (baro-ai)

| 규칙 | 값 | 구현 위치 |
|------|-----|-----------|
| 카테고리 | 요청한 코드가 상품의 분류 코드나 상위 분류 경로에 포함되면 검색 대상이 된다. | [쇼핑 분류표](../../product/catalog-categories.md) · `ProductQueryFactory.applyCategoryFilter` |
| 상품 이벤트 처리 | 한 번에 최대 5건을 읽고 다음 조회까지 15분을 허용한다. 재시도 가능한 오류는 1초 간격으로 최대 두 번 재시도하도록 설정한다. 실패 메시지는 `product-events.DLT`로 발행을 시도한다. 묶음 중간의 메시지를 객체로 변환하지 못했을 때 실제 처리 재개 위치와 발행 성공 여부는 별도 검증이 필요하다. | `KafkaConsumerConfig` · [실패 메시지 발행 설정](../../../src/main/java/com/barofarm/ai/config/KafkaDeadLetterConfig.java) · [기존 처리량 측정](../../audits/keyword-search/002-index-throughput-and-search-log.md) · [당시 시간 상한 정정](../../audits/cart-recipe/010-unit-wide-audit.md) |
| 색인 시 원격 호출 | 상품별 재료명은 판매명·분류·추출 버전이 같은 결과를 재사용하고 입력 변경이나 미처리 시 모델로 추출한다. | `ProductIndexService`, `ProductIngredientIndexer` |
| 구매 카드 조회 | 원문에서 확인한 부족 재료의 이름 또는 사전에 등록된 동의어와 상품의 `normalizedIngredientName`이 일치하고 판매 상태·가격 조건을 만족하는 후보를 찾는다. | `ProductQueryFactory.purchaseCandidates` |
| 정확 매칭 | `match_phrase`, `slop=1`, boost 2.0 | `applyExactMatch` |
| 일반 매칭 | `match`, `OR`, boost 1.0 | `applyNormalMatch` |
| 오탈자 매칭 | 검색어 2글자 이상일 때만, `productName.word`(standard text) 대상, `fuzziness=1`(단어마다 한 글자), `prefixLength=1`, boost 0.3 | `applyFuzzyMatch` |
| 키워드 검색 정렬 | 점수가 높은 순서로 정렬하고 동점이면 `updatedAt`이 최신인 상품을 먼저 보여 준다. 이벤트에서는 이벤트 생성 시각, 재색인에서는 상품 수정 시각을 사용한다. 시각이 없으면 색인 시각을 쓴다. | `ProductQueryFactory` · `ProductIndexService` · `ProductReindexService` |
| 검색 응답 조회 | `_source`에서 `vector` 제외 | `search` |
| 페이징 상한 | `page ≥ 0`, `size` 1~100, `(page + 1) × size ≤ 10,000` | `toPageable` |
| 상태 필터 | `ON_SALE`·`DISCOUNTED` | `applyStatusFilter` |
| 자동완성 최소 길이 | 2글자 | `autocomplete` |
| 자동완성 개수 상한 | `size` 1~20 | `autocomplete` |
| 자동완성 캐시 | Caffeine 최대 1,000개·TTL 5분·인스턴스별 | `CacheConfig`, [`decisions/001`](../../decisions/001-autocomplete-caching.md) |
| 자동완성 접두어 길이 | `edge_ngram` 1~20자, `token_chars` letter·digit | `settings/autocomplete-analyzer.json` |
| 자동완성 쿼리 | `productName.ac`에 `match`(`operator=and`) + 상태 필터. 색인 쪽 `edge_ngram`이 이미 접두어를 갖고 있어 조회에서 다시 확장하지 않는다. **2026-09-08부터 별도 인덱스가 아니라 상품 문서의 서브필드다** — 한 상품을 두 인덱스에 나눠 쓰면 한쪽만 성공할 수 있고 구매 가능 상태 목록도 두 곳에 갈라졌기 때문이다 | `ProductAutocompleteService.autocomplete` |
| 검색 로그 | **없다.** 검색 API는 부작용이 없는 조회다. `X-User-Id` 헤더도 더 이상 읽지 않는다(2026-09-07, [`audits/taste-vector/005`](../../archive/taste-vector/005-signal-and-weight-simplification.md) A-1) | — |

### 배포 전제 (게이트웨이·인프라)

| 항목 | 값 | 근거 |
|------|-----|------|
| 진입 경로 | `baro-gateway` `/ai-service/**` → `http://baro-ai:8080` | `baro-gateway/.../application-prod.yml:127-132` |
| 인증 | **prod 라우트에 `AuthenticationFilter` 없음.** 토큰 없이 도달하고 `X-User-Id`는 클라이언트 값이 그대로 전달 | 동일 |
| 게이트웨이 타임아웃 | 응답 5초 | `baro-gateway/.../application-prod.yml:29-30` |
| 레이트 리밋 | 전 라우트 공통 50/초, 버스트 100, 키는 `X-User-Id` 또는 IP(접속 주소) | `TrafficControlConfig` |
| 인스턴스 수 | CPU(중앙 처리 장치) 사용률 목표를 70%로 두고 인스턴스를 1~3개로 자동 조절한다. 자동완성 캐시는 인스턴스마다 따로 둔다. | `k8s/apps/baro-ai/hpa.yml` |
| Elasticsearch | 로컬 8.12.0(nori 없음) / 운영 9.1.2 커스텀 이미지(nori 설치) / 클라이언트 8.13.3 | `docker-compose.data.yml`, `docker/elasticsearch/Dockerfile` |

## 검증 시나리오

### 정상

- [x] 키워드 + 카테고리 + 가격 조합 검색
- [x] 키워드 없이 필터만 검색
- [x] 자동완성 2글자 이상

### 엣지 · 실패

- [x] 자동완성 1글자 → 빈 배열
- [x] 벡터가 없는 상품도 색인하고 조회한다.
- [x] 검색에 부가 작업이 없다 — 회원 검색 963회에서 비동기 제출 0건(2026-09-07 로컬 확인)
- [ ] `"청송사고"`(오탈자) 검색 → `productName.word` 전환 후 `"청송사과 프리미엄 1kg"`이 나와야 한다 (2026-09-05 리팩터, 로컬 Elasticsearch 미기동으로 미확인)

### 수동 확인 (로컬)

2026-09-05 리팩터 시점에 로컬 Elasticsearch를 띄우지 못해 아래는 모두 **미확인**이다.

- [ ] 오탈자 1글자 검색어로 Before/After 결과 수 비교
- [ ] `"청송 사과"`(두 단어) 자동완성 Before(빈 배열)/After(1건) 비교. `"토마"`·`"청송사"`는 Before/After 같은 목록·순서
- [ ] `logging.level.tracer=TRACE`로 검색 1회 호출해 Elasticsearch 응답 본문 크기 Before/After 비교
- [ ] `page=1000&size=10` Before(500)/After(400 한글 메시지), `size=0` Before(400 영문)/After(400 한글)
- [ ] 과거 시각 `updatedAt`을 실은 이벤트 1건을 발행해 색인된 문서의 `updatedAt`이 이벤트 값과 같은지
- [ ] 자동완성 2회 호출 시 두 번째가 Elasticsearch 요청 없이 응답하는지(캐시 프록시 유지 확인)

## 완료 기준

- [x] 기능 구현
- [ ] 위 "수동 확인 (로컬)" 절차 — 로컬 Elasticsearch 미기동으로 2026-09-05 리팩터에서는 수행하지 못했다
- [x] `./gradlew :baro-ai:test` — 이 단위 43건 통과 (`ProductSearchServiceTest` 8 · `ProductIndexServiceTest` 10 · `ProductEventConsumerTest` 5 · `ProductAutocompleteServiceTest` 2 · `ProductReindexServiceTest` 6 · `ProductReindexControllerTest` 4 · `ProductIngredientNormalizerTest` 5 · `ProductIndexAndSearchIntegrationTest` 3). 저장소 전체는 17클래스 93건(2026-09-09 감사 010 반영 뒤 `./gradlew :baro-ai:test` 실행 기준)

## 9월 점검 기록과 후속 확인

아래 표의 미정 표기는 당시 의사결정 기록이다. 현재 상품 색인은 기존 문서의 벡터를 보존한다. [현재 색인 구현](../../../src/main/java/com/barofarm/ai/search/service/ProductIndexService.java)

| 항목 | 상태 | 비고 |
|------|------|------|
| 오탈자 매칭이 keyword 전체 문자열 대상 | 해소 | 2026-09-05 `productName.word` 전환 |
| 자동완성이 색인 `edge_ngram` + 조회 `match_phrase_prefix` 이중 접두어 | 해소 | 2026-09-05 `match`(`operator=and`)로 단순화 |
| 검색 응답 조회가 벡터·재료명까지 `_source` 전체 | 해소 | 2026-09-05 `vector` 제외. 현재 `normalizedIngredientName`은 조회 대상이다. |
| prod 게이트웨이 무인증·`X-User-Id` 위조 가능 | 확정 | 게이트웨이 소유자 확인 `[미정]`. 검색 자체는 비로그인 허용이 의도일 수 있음 |
| 상태만 바뀐 수정에도 임베딩·LLM 재호출 | 과거 동작 | 현재 색인기는 기존 벡터와 재사용 가능한 재료 판정을 유지한다. 당시에는 발행 측이 diff를 안 하므로 baro-ai가 상품명 변경 여부로 건너뛸지 `[미정]` |
| 로컬 Nori | 확인 | 도매 상품 검색 서버에서 Nori 매핑으로 상품과 원문 레시피를 조회했다. |
| Elasticsearch 서버 9.1.2 vs 클라이언트 8.13.3 | 확정 | 헬스 인디케이터가 꺼져 있는 이유. 인프라 소유자 확인 `[미정]` |
| `spring.kafka.consumer.*` yml 값이 커스텀 팩토리에 안 읽힘 | 확정 | [`audits/search/001`](../../archive/search/001-index-path.md) C-1 |
| 이벤트의 `updatedAt`은 이벤트 생성 시각 | 확정 | 발행 측이 `Instant.now()`를 찍어 보낸다(`ProductEvent.from`). 색인 시각을 쓰던 흔들림은 2026-09-05에 없앴지만, 재발행으로 전체를 다시 색인하면 최신순이 무의미해진다. 발행 모듈 담당자 확인 `[미정]` — [`open-items.md`](../../audits/open-items.md) B-11 |
| 수동 재색인 | 구현 | 관리자 API가 쇼핑 목록을 한 번에 한 페이지씩 읽어 색인한다. |
| ~~검색 로그 유실 가능~~ | **해소(2026-09-07)** | 실측에서 유실률이 37~65%로 확인됐고([`audits/taste-vector/004`](../../archive/taste-vector/004-executor-fix-measurement.md)), 그 뒤 검색 로그 자체를 없애 리스크가 사라졌다 |
| Gemini 무료 티어 한도 | 과거 실험 | 현재 상품 재색인 시 임베딩을 생성하지 않는다. 2026-09-06 실측: 임베딩을 1건씩 보내면 13번째부터 429, 10건 묶음은 연속 성공. 당시 재색인 규모가 크면 유료 티어 또는 묶음 크기 조정이 필요 `[미정]` |
| `application-local.yml` 없음 | 확정 | 로컬 기동 시 Gemini 키·Kafka 주소를 env로만 줘야 함 |

## 관련 문서

- [장바구니 추천](../cart-recipe/product-ingredient-search.md)에서는 색인된 이름으로 원문과 부족 재료의 구매 상품을 연결한다.
- [`taste-vector-pipeline.md`](https://github.com/dogs-team/baro-farm-be/blob/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai/docs/specs/taste-vector/taste-vector-pipeline.md) — 개인화 추천. 2026-09-07부터 검색과 코드 의존이 없다
- [`audits/search/001-index-path.md`](../../archive/search/001-index-path.md) · [`002-llm-prompt-tuning.md`](../../archive/search/002-llm-prompt-tuning.md) — 이전 라운드 감사
- [자동완성 캐시 결정](../../decisions/001-autocomplete-caching.md)

## 변경 이력

| 날짜 | 변경 |
|------|------|
| 2026-09-09 | `ProductSearchService`(426줄)를 질의 조립(`ProductQueryFactory`)·검색·자동완성(`ProductAutocompleteService`) 셋으로 분리. **전체 재색인 관리 API**(`POST /api/v1/search/admin/reindex`, 관리 토큰 필요) 신설 — 인덱스를 새로 만든 뒤 상류에 재발행을 부탁하지 않고 직접 채운다. Elasticsearch 응답 상한 30초 → 3초 |
| 2026-09-08 | 자동완성을 `product-autocomplete` 인덱스에서 `product.productName.ac` 서브필드로 통합(이중 쓰기·상태 목록 이원화 제거). 색인에 변경 감지 도입 — 상품명이 그대로면 임베딩·재료명을 재사용. Testcontainers 통합 테스트 3건 추가 |
| 2026-09-04 | 초안 — 기존 구현을 코드 기준으로 역작성(retro-spec) |
| 2026-09-04 | `search/`에서 작업 단위 `keyword-search/`로 이동. 발행 모듈(`baro-shopping`) 규칙·게이트웨이·인프라 전제·오탈자 매칭 리스크 추가 |
| 2026-09-05 | 감사 001 A·B 전 항목 반영 — 오탈자 매칭 필드·허용 범위·최소 길이 변경, 자동완성 쿼리 단순화, `_source`에서 벡터 제외, 페이징 검증·`SearchErrorCode` 신설, 자동완성 조회를 `ProductSearchService`로 이동, `updatedAt`을 이벤트 값으로 |
| 2026-09-05 | `updatedAt` 서술 정정 — 이벤트 값은 "상품이 바뀐 시각"이 아니라 **발행 시각**이다(발행 측 `Instant.now()`). 비즈니스 규칙·흐름 행을 고치고 남은 한계를 리스크 표에 추가 |
| 2026-09-06 | 감사 002 반영 — 상품 이벤트 묶음 소비(poll당 5건·15분)와 묶음 색인(임베딩 1회·인덱스당 bulk 1회, 실패 시 상품별 폴백), 검색 로그 적재를 비동기 작업으로 이동, 페이징·자동완성·색인 단위 테스트 도입. 측정 M-3 근거 |
| 2026-09-07 | 검색 로그 적재를 **제거**. 검색이 취향 신호에서 빠지면서 소비자가 없어졌다(감사 [`taste-vector/005`](../../archive/taste-vector/005-signal-and-weight-simplification.md) A-1). 검색 API는 이제 부작용 없는 조회이고 `X-User-Id`를 읽지 않는다 |
