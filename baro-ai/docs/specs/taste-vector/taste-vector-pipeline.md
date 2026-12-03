# 취향 벡터 파이프라인

행동 로그 수집 · 프로필 임베딩 · 개인화 추천을 다룬다. 사용자의 장바구니·주문 행동을 로그로 모아 하나의 벡터(프로필 벡터)로 압축하고, 그 벡터와 가까운 상품을 추천하는 작업 단위의 스펙이다. 이벤트를 **발행하는 다른 모듈**(`baro-shopping`·`baro-order`)의 규칙까지 포함해, 이 기능이 실제로 어떤 조건에서 어떤 값을 받아 동작하는지를 코드 기준으로 적었다. 감사([`audits/taste-vector/`](../../audits/taste-vector/))·리팩터·포트폴리오가 이 문서를 계약값의 근거로 삼는다.

> 상태: Implemented (2026-09-05 프로필 계산 재설계 반영, 타 모듈 발행부 포함)
> MVP: In scope
> 관련 BR: N/A (비즈니스 규칙은 아래 표가 유일한 표현)

## 언제 이 문서를 보는가

- 개인화 추천이 "왜 이 상품을 추천했는지"를 로그·가중치 수준에서 설명해야 할 때
- cart/order 이벤트의 필드 의미와 발행 조건, 그중 무엇을 실제로 받아 저장하는지 확인할 때
- 프로필 벡터 갱신 시점·비용을 바꾸는 감사·리팩터 전에 현재 계약을 확인할 때

## 목표

최근 30일의 장바구니·주문 로그를 행동 종류로 가중해 사용자 취향을 벡터 하나로 표현하고, 매 요청마다 상품 벡터와 비교해 다양성 있는 Top-K 상품을 돌려준다.

## 배경

장바구니·주문 로그는 다른 모듈이 `baro-common`의 `@TrackHistory` AOP로 발행한 Kafka 이벤트를 받아 저장한다. 로그는 이벤트를 받을 때 저장하고, 프로필 벡터는 저장하지 않고 개인화 추천 요청 때 계산한다(2026-09-08). 2026-09-07까지는 검색도 신호였으나 뺐다 — 검색은 사용자가 고른 상품이 아니라 검색 엔진이 상위에 올린 상품을 취향으로 삼는 방식이었다([`audits/taste-vector/005`](../../audits/taste-vector/005-signal-and-weight-simplification.md) A-1). 프로필 벡터는 외부 임베딩 API를 부르지 않고 상품이 이미 가진 벡터를 섞어 만든다(2026-09-05 재설계). 상품 쪽 벡터와 벡터 검색 자체는 [`vector-similarity`](../vector-similarity/vector-similarity-search.md)가 담당하고, 이 문서는 사용자 쪽 벡터와 그것을 쓰는 개인화 추천만 다룬다.

## 용어

| 용어 | 뜻 | 상세 |
|------|-----|------|
| 행동 로그 | 장바구니 변경·주문 확정 1건을 ES 문서로 저장한 것 | [`glossary.md`](../../product/glossary.md) |
| 이벤트 봉투 | `baro-common`이 Kafka로 보내는 `{event, ts, userId, payload}` 구조 | `HistoryEnvelope` |
| 행동 비중 | 로그 1건이 취향에 기여하는 정도. **행동 종류 하나로만** 정해진다(값은 아래 비즈니스 규칙). 상품의 비중은 그 상품 로그 비중의 합이고, 장바구니 삭제는 그 이전 장바구니 비중을 지운다. 경과 시간 축은 2026-09-06, 수량 축은 2026-09-07에 삭제했다 | `calculateEventWeight`·`aggregateByProduct` |
| 프로필 벡터(취향 벡터) | 로그에 등장한 상품들의 벡터를 행동 비중대로 섞어 길이를 1로 맞춘 벡터(차원은 데이터 모델 표). 저장하지 않고 요청 시 계산한다 | `TasteProfile.vector` |
| 갱신 스킵 게이트 | 비중이 남은 서로 다른 상품이 최소 개수에 못 미치면 프로필을 만들지 않는 조건(값은 아래 비즈니스 규칙) | `MIN_PRODUCTS_FOR_EMBEDDING` |
| 경험 상품 | 최근 장바구니·주문 로그를 상품별로 묶었을 때 **비중이 남은** 상품. 추천에서 제외 | `TasteProfile.experiencedProductIds` |

## 흐름

발행 모듈부터 응답까지 한 줄에 한 단계씩 적었다. 코드 위치는 이 저장소 기준이다.

| 단계 | 어디서 | 무엇을 | 근거 |
|------|--------|--------|------|
| 1. 장바구니 이벤트 발행 | `baro-shopping` `CartService.addItem`·`updateQuantity`·`removeItem` | `@TrackHistory`가 붙은 세 메서드만 `HistoryAspect`를 거쳐 `cart-events`로 발행. 값은 이벤트 봉투 JSON **문자열**, 키는 `userId` | `baro-shopping/.../cart/application/CartService.java:57,78,111`, `baro-common/.../HistoryLogWriter.java:78` |
| 2. 주문 이벤트 발행 | `baro-order` `InventoryConfirmedConsumer.handle` | 재고 확정 이벤트(`inventory-confirmed`)를 받아 주문을 `CONFIRMED`로 바꾸는 메서드에만 `@TrackHistory(ORDER_CONFIRMED)`가 있다. `userId`는 HTTP 헤더가 아니라 주문 엔티티에서 매퍼가 조회 | `baro-order/.../InventoryConfirmedConsumer.java:47`, `OrderConfirmedHistoryPayloadMapper.java:41-47` |
| 3. 이벤트 소비 | `CartEventConsumer`·`OrderEventConsumer` | 그룹 `ai-service-cart`·`ai-service-order`, `auto-offset-reset=earliest`. 발행 측 enum을 그대로 `user_behavior_logs`에 저장한다. **여기서 하는 일은 로그 적재뿐이다**(2026-09-08 — 프로필 갱신 요청을 뺐다). 문서 ID는 `{도메인}-{파티션}-{오프셋}`(주문은 `-{항목 순번}` 추가). 도메인 접두어는 토픽마다 파티션·오프셋이 따로 세어져 한 인덱스에서 겹치는 것을 막는다 | [`CartEventConsumer.java`](../../../src/main/java/com/barofarm/ai/event/consumer/CartEventConsumer.java), [`OrderEventConsumer.java`](../../../src/main/java/com/barofarm/ai/event/consumer/OrderEventConsumer.java) |
| 4. 취향 벡터 계산 | `UserProfileEmbeddingService.computeProfile` | **개인화 추천을 요청받았을 때 그 자리에서 계산한다**(2026-09-08 — 미리 만들어 저장하던 방식을 없앴다). 30일 내 행동 로그를 유형 구분 없이 최신 10개 조회 → 상품별 비중 계산(장바구니 삭제는 같은 상품의 이전 장바구니 비중을 지움) → 게이트(상품 3개) → 상품 벡터 일괄 조회 → 가중 평균 + L2 정규화 → `TasteProfile` 반환(저장하지 않음) | [`UserProfileEmbeddingService.java`](../../../src/main/java/com/barofarm/ai/embedding/application/UserProfileEmbeddingService.java) |
| 5. 개인화 추천 | `PersonalizedRecommendService.recommendProducts` | 프로필 벡터 계산 → 경험 상품 제외로 후보 `topK×3`개 벡터 검색 → 카테고리당 최대 2개 상한으로 고르기(2026-09-09, 다양화 삭제) → 응답. 카테고리 보너스는 주지 않는다 | [`PersonalizedRecommendService.java`](../../../src/main/java/com/barofarm/ai/recommend/application/PersonalizedRecommendService.java) |

## API / 인터페이스

| Method | Path | 인증 | 설명 |
|--------|------|------|------|
| GET | `/api/v1/recommendations/personalized/{userId}` | `X-User-Id` 헤더가 오면 경로와 대조해 다르면 403 `USER_MISMATCH`. 헤더가 없으면 경로 값을 그대로 쓴다(2026-09-08) | `topK` 쿼리, 기본 5, 허용 1~50(2026-09-09, `VectorRecommendPipeline.MAX_TOP_K`). 취향 벡터를 만들 수 없으면 빈 배열 |

응답은 `ResponseDto<ProductSummaryResponse[]>`(data에 productId·productName·productCategoryName·price)다. 2026-09-05에 검색 API와 envelope를 통일해, 성공·실패 응답 모양이 같아졌다.

성공:

```json
[{ "productId": "…", "productName": "햇사과 1kg", "productCategoryName": "제철 과일", "price": 23000 }]
```

### 에러

범위를 벗어난 추천 개수는 400으로 끊는다(2026-09-05 신설). 그전에는 `topK=0`·음수가 조용히 빈 배열로 나가 원인을 알 수 없었다. 유사 상품 추천 API도 같은 코드를 쓴다 — 상세는 [`vector-similarity`](../vector-similarity/vector-similarity-search.md) "에러" 절.

| 코드 | HTTP | 조건 |
|------|------|------|
| `INVALID_TOP_K` | 400 | `topK < 1` 또는 `topK > 50` |

프로필 없음·행동 로그 부족은 에러가 아니라 **200 + 빈 배열**로 나간다.

## 데이터 모델

매핑 SSOT는 [`ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md`](../../ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md)다. 이 단위가 쓰는 인덱스만 요약한다.

| 인덱스 | 문서 | 핵심 필드 | 쓰는 곳 |
|--------|------|-----------|---------|
| `user_behavior_logs` | `UserBehaviorLogDocument` | id(`{도메인}-{파티션}-{오프셋}`, 주문은 `-{항목 순번}` 추가), userId, productId, productName, eventType(`HistoryEventType` enum), occurredAt | 이벤트 소비가 쓰고 취향 벡터 계산이 읽음. 2026-09-09에 `cart_event_logs`·`order_event_logs`를 합쳤다 |
| `product` | `ProductDocument` | vector(768) — 프로필 계산의 재료 | [`vector-similarity`](../vector-similarity/vector-similarity-search.md)가 쓰고 6단계가 읽음 |

`eventType`은 발행 측(`baro-common`)의 `HistoryEventType`을 그대로 저장한다. 문자열로 옮겨 적지 않으므로 계산 쪽 비교값과 어긋날 수 없고, 발행 측에 종류가 추가되면 컴파일이 실패해 알아차리게 된다.

## 비즈니스 규칙

### 발행 측 (다른 모듈 — baro-ai가 바꿀 수 없는 전제)

| 규칙 | 값 | 근거 |
|------|-----|------|
| 이벤트가 나가는 장바구니 조작 | 담기(`CART_ITEM_ADDED`)·수량 변경(`CART_QUANTITY_UPDATED`)·항목 삭제(`CART_ITEM_REMOVED`) 3가지뿐. **비우기·게스트 병합·옵션 변경 병합은 이벤트 없음** | `CartService.java:94-153` |
| `quantity`의 의미 | ADD = 이번에 담은 **증분**, UPDATE = 변경 후 **새 총량**, REMOVE = 삭제 직전 **전량**. **2026-09-07부터 baro-ai는 이 값을 받지도 저장하지도 않는다** — 의미가 갈리는 것이 수량 축을 뺀 근거 중 하나였다 | `CartAddHistoryPayloadMapper.java:49`, `CartQuantityUpdateHistoryPayloadMapper.java:38`, `CartRemoveHistoryPayloadMapper.java:64` |
| 게스트 장바구니 | `userId`가 없으면 Kafka 발행을 건너뛴다(파일 로그만 남음). 게스트 행동은 취향 벡터에 들어오지 않는다 | `HistoryLogWriter.java:66-70` |
| 주문 확정 시점 | 결제 성공 직후가 아니라 `baro-shopping`이 예약 재고를 확정해 `inventory-confirmed`를 보낸 뒤 `baro-order`가 그것을 받은 시점. 상태 `AWAITING_PAYMENT → CONFIRMED` | `InventoryConfirmedConsumer.java:53-57` |
| 주문 취소 | `OrderCancelledHistoryPayloadMapper`는 있으나 `@TrackHistory(ORDER_CANCELLED)`를 붙인 곳이 저장소 전체에 **없다**. 취소 이벤트는 발행되지 않는다 | 저장소 전체 grep 2026-09-04 |
| 주문 항목의 상품명·카테고리 | 주문 생성 요청에 담긴 값의 스냅샷. 상품 서비스에서 다시 조회하지 않는다 | `OrderItem.java:33-37`, `OrderService.java:54-64` |
| 발행 신뢰성 | 아웃박스 없이 `KafkaTemplate.send` 직접 호출. 실패는 WARN 로그로 삼켜지므로 유실 가능 | `HistoryLogWriter.java:45-53` |
| 파티션 키 | `userId` 문자열 → 같은 사용자 이벤트는 같은 파티션에서 순서 보장 | `HistoryLogWriter.java:78` |

### 수신·계산 측 (baro-ai)

| 규칙 | 값 | 구현 위치 |
|------|-----|-----------|
| 조회 기간 | 최근 30일 | `LOOKBACK_DAYS` |
| 로그 상한 | 유형 구분 없이 최신 **10개**(2026-09-09 인덱스 통합 전에는 장바구니·주문 각 5개였다) | `RECENT_LOG_LIMIT = 10` |
| 계산 스킵 게이트 | 비중이 남은 **서로 다른 상품**이 3개 미만이면 프로필을 만들지 않음. 2026-09-15 전에는 로그 건수를 세서, 한 상품의 로그 3건만으로도 그 상품 하나짜리 취향이 만들어졌다([`audits/taste-vector/006`](../../audits/taste-vector/006-behavior-weight-semantics.md) B-1). 값 3의 근거는 없다 | `MIN_PRODUCTS_FOR_EMBEDDING` |
| 행동 가중치 | 주문 CONFIRMED 3 · 장바구니 ADD 2 · UPDATE 1 / 삭제 REMOVE·취소 CANCELLED 0. 값 자체의 기록된 근거는 없고 비율만 결과에 작동한다([`audits/taste-vector/006`](../../audits/taste-vector/006-behavior-weight-semantics.md) D-1) | `calculateEventWeight` |
| 행동 비중 | 로그 1건이 취향에 기여하는 정도 = **행동 가중치 그 자체**(범위 0 또는 1~3). 곱하는 축이 더 없다. 시간 감쇠 축은 2026-09-06에, 수량 축은 2026-09-07에 뺐다 — 앞은 L2 정규화가 소거해 효과가 없었고([`002`](../../audits/taste-vector/002-weight-axes-and-tests.md) F-1·F-2), 뒤는 수량이 선호의 세기가 아니라 소비량이었다([`005`](../../audits/taste-vector/005-signal-and-weight-simplification.md) A-2) | `calculateEventWeight` |
| 장바구니 삭제 | 삭제 로그만 버리는 것이 아니라 **같은 상품의 그 이전 장바구니 비중(담기·수량 변경)을 지운다.** 비중이 남지 않은 상품은 가중 평균과 경험 상품 양쪽에서 빠져 다시 추천될 수 있다. 주문 확정 비중은 남는다 — 주문 흐름이 장바구니를 비우지 않아, 구매 뒤 장바구니를 정리하는 삭제가 구매 신호를 지우면 안 되기 때문이다. 삭제 뒤 다시 담으면 다시 쌓인다(2026-09-15, [`audits/taste-vector/006`](../../audits/taste-vector/006-behavior-weight-semantics.md) A-1) | `aggregateByProduct` |
| 같은 상품의 로그 | 비중을 합산한다(담기 2 + 주문 3 = 5). 상품당 한 번만 셀지는 추천 품질을 잴 수단이 생긴 뒤 정한다([`audits/taste-vector/006`](../../audits/taste-vector/006-behavior-weight-semantics.md) C-1) | `aggregateByProduct` |
| 주문 취소 | 비중 0이지만 **지금은 발행되지 않고**, 들어와도 로그에 주문 ID가 없어 같은 상품의 주문 확정 비중을 지우지 못한다(리스크 표) | `calculateEventWeight` |
| 프로필 벡터 계산 | 로그 상품의 `ProductDocument.vector`를 비중대로 더한 뒤 **L2 정규화**. 비중 합으로 나누는 단계는 정규화가 흡수하므로 코드에 없다 | `blendIntoProfileVector` |
| 벡터 없는 상품 | 아직 색인되지 않았거나 임베딩이 실패한 상품, 차원이 다른 상품은 조용히 건너뛴다. 쓸 수 있는 벡터가 하나도 없으면 프로필을 만들지 않는다(빈 결과) | `loadProductVectors` |
| 외부 임베딩 호출 | **없음.** 프로필 계산 시 외부 모델 호출 0회, ES 조회만 남는다 | — |
| 경험 상품 | 상품별로 묶은 뒤 비중이 남은 productId(상품 단위라 중복 없음) | `TasteProfile.experiencedProductIds` |
| 계산 시점 | **개인화 추천 요청 때마다**(2026-09-08). 이벤트 소비는 로그만 적재하고 재계산을 부르지 않는다. 빈도 제한은 두지 않는다 — 가장 비쌌던 Gemini 호출이 빠져 제한할 이유가 없어졌다 | 4단계 |
| 비동기 실행 | **없다**(2026-09-08). 취향 벡터를 추천 시점에 계산하게 되면서 전용 실행자와 트리거 빈을 지웠다. 미리 만들어 두는 대가로 쓰기 증폭(이벤트 1건당 ES 왕복 4회)·동시 갱신 시 덮어쓰기·부하 시 갱신 유실을 안고 있었는데, 계산이 벡터 열 개 평균이라 요청 때 해도 차이가 없었다 | — |
| 대기열 초과 처리 | **해당 없음**(2026-09-08). 갱신을 대기열에 넣지 않으므로 버려질 일이 없다. 그전에는 큐가 가득 차면 그 갱신을 버렸다 | — |
| 추천 후보 규모 · 상태 필터 | [`vector-similarity`](../vector-similarity/vector-similarity-search.md) 비즈니스 규칙과 같다(후보 규모·상태 필터는 그쪽이 SSOT) | `PersonalizedRecommendService` |
| 카테고리 일치 보너스 | **없다.** 취향 벡터가 이미 선호 카테고리 쪽으로 기울어 있어 정보가 중복되고, 후보가 한 카테고리로 쏠리면 카테고리 상한이 그 안에서만 고르게 된다. 유사 상품 추천 경로의 보너스도 2026-09-05에 함께 삭제됐다 | `VectorRecommendPipeline` |
| 고르기 | 유사도 순서를 지키며 같은 카테고리를 최대 2개까지만 담는다. 값·동작은 `vector-similarity` 비즈니스 규칙이 SSOT | `VectorRecommendPipeline.selectWithCategorySpread` |
| 컨슈머 실패 처리 | 로그 저장 예외는 다시 던지고, 1초 간격 2회 재시도 뒤 `{토픽}.DLT`로 옮긴다(2026-09-08 `KafkaDeadLetterConfig`). 값을 이벤트로 못 바꾸는 레코드는 재시도 없이 한 번 기록하고 건너뛴다(`ErrorHandlingDeserializer`) | `KafkaConsumerConfig` cart·order 팩토리 |
| 재시도의 안전성 | 로그 문서 ID가 `{도메인}-{파티션}-{오프셋}`이라 같은 레코드를 다시 처리해도 같은 문서를 덮어쓴다. 도메인 접두어는 두 토픽이 파티션·오프셋을 따로 세기 때문에 필요하다 | `UserBehaviorLogDocument.id` |
| 취향 벡터를 만들지 못함 | 빈 결과. 개인화 추천은 빈 목록으로 나간다(오류가 아니라 "아직 판단할 근거가 없음") | `UserProfileEmbeddingService.computeProfile` |

## 검증 시나리오

### 정상

- [x] 서로 다른 상품 3개에 담기 2회 + 주문 확정 1회 → 추천 요청 시 프로필 계산 → 응답에 경험 상품이 없고 `topK`개 이하 (2026-09-07 로컬 확인은 프로필을 저장하던 시점이라 이벤트 3건째에 프로필이 생기는 것으로 확인했다)
- [x] 같은 사용자에게 이벤트가 더 오면 → 다음 추천 요청이 최신 로그로 다시 계산

### 엣지 · 실패

- [x] 비중이 남은 상품 2개 이하 → 프로필 없음 → 추천 빈 배열. 한 상품의 로그 3건도 여기에 해당한다(2026-09-15 단위 테스트 `computeProfile_fewerThanThreeProducts_returnsEmpty`)
- [x] 담았다가 뺀 상품 → 취향과 경험 상품 양쪽에서 빠진다(단위 테스트 `computeProfile_removedAfterAdded_dropsProduct`)
- [x] 산 뒤 장바구니에서 뺀 상품 → 주문 확정 비중은 남는다(단위 테스트 `computeProfile_removeKeepsConfirmedOrder`)
- [x] 뺐다가 다시 담은 상품 → 다시 취향에 들어간다(단위 테스트 `computeProfile_readdedAfterRemove_counts`)
- [x] 프로필은 있는데 후보 상품이 0개(전부 품절) → 빈 배열
- [ ] 장바구니 삭제 이벤트만 있는 사용자 → 비중이 전부 0이라 프로필이 만들어지지 않는다(추천은 빈 배열)
- [ ] 로그의 상품이 모두 아직 색인되지 않아 벡터가 없는 경우 → 프로필이 만들어지지 않는다

### 수동 확인 (로컬 — ES·Kafka 기동 필요)

2026-09-05 재설계 시점에는 로컬 인프라를 띄우지 못해 실행하지 못한 절차다. 2026-09-22에 가중 평균 계산 부분을 로컬 ES·Kafka에서 실행했다 — 절차·수치는 [`refactor-log.md`](../../audits/taste-vector/refactor-log.md) 2026-09-22 절, 원본은 [`localbench/weighted-average-verify-20260922-193600.json`](../../audits/taste-vector/localbench/weighted-average-verify-20260922-193600.json)에 있다. 체크되지 않은 항목은 아직 실행하지 않았다.

- [x] ~~이벤트 발행 후 프로필 갱신이 별도 스레드(`profile-update-*`)에서 도는지~~ **해당 없음(2026-09-08)** — 비동기 갱신 자체를 없애 컨슈머는 로그만 적재하고, 프로필은 추천 요청 스레드에서 계산한다
- [x] 검색은 취향에 아무 부작용도 만들지 않는다 — 회원 검색 963회에서 비동기 작업 제출 0건(2026-09-07 로컬 확인, [`005`](../../audits/taste-vector/005-signal-and-weight-simplification.md))
- [x] 가중 평균이 규칙대로 계산되는지 — **정확 검증 A1~A6 통과(2026-09-22)**. 서로 겹치지 않는 벡터(e1~e4)를 가진 상품 4개로 담기·주문·삭제·주문 뒤 장바구니 정리·게이트 2종을 흘렸다. 결과 벡터는 위 비즈니스 규칙으로 계산한 값과 칸별 2.5×10⁻⁸ 안에서 같았고, 경험 상품과 빈 결과도 기대대로였다. 행동 로그는 Kafka 컨슈머 경로로 넣었다
- [x] 실제 임베딩에서 비중이 방향을 바꾸는지 — **상대 검증 B1~B3 통과(2026-09-22)**. 과일 셋을 담으면 과일과의 코사인(0.8915~0.8938)이 축산·채소(0.7004~0.7461)보다 높다. 사과를 주문하면 사과가 가장 가깝다(0.9231). 한우를 담았다 빼면 벡터가 한우를 담기 전과 칸마다 같다. 세 번 계산하는 동안 임베딩 호출 0회
- [x] ~~사과만 담은 사용자의 프로필과 `product` 인덱스의 사과 문서 벡터의 코사인 유사도가 0.99 이상인지~~ **대체(2026-09-22)** — 2026-09-15에 게이트가 서로 다른 상품 3개로 바뀌어, 사과 하나만 담은 사용자는 프로필이 만들어지지 않는다. 위 두 항목이 이 절차를 대신한다
- [ ] 개인화 추천 응답이 채워지는지(취향 벡터는 더 이상 저장되지 않으므로 인덱스로 확인할 수 없다 — 응답으로 확인한다). 2026-09-22 확인은 계산 결과를 임시 엔드포인트로 직접 받아서, 이 항목은 여전히 열려 있다
- [ ] `cart-events`에 `{not json` 1줄을 넣고 곧이어 정상 이벤트 1건 → `DeserializationException` ERROR 1회 뒤 정상 이벤트가 처리되는지
- [ ] ES를 잠시 멈추고 이벤트 1건 → 실패 ERROR가 1초 간격 3줄인지(재설계 전에는 같은 초에 10줄)
- [x] `GET user_behavior_logs/_search`의 `_id`가 `cart-{파티션}-{오프셋}`·`order-{파티션}-{오프셋}-{순번}` 형식이고, `eventType`이 `CART_ITEM_ADDED` 같은 enum 이름 문자열로 저장되는지 — 2026-09-22 확인(`cart-0-22`·`order-0-0-0`). 두 토픽에서 같은 위치 번호가 생기지 않아, 서로 덮어쓰지 않는지는 보지 못했다
- [ ] 경험 상품이 추천 후보에서 실제로 빠지는지(저장하지 않으므로 인덱스가 아니라 응답으로 확인한다)

## 완료 기준

- [x] 기능 구현 및 수동 확인
- [x] `./gradlew :baro-ai:test` — 이 단위 12건 통과 (`UserProfileEmbeddingServiceTest`, 2026-09-15 `computeProfile` 경로 5건 추가). 저장소 전체 98건 통과(2026-09-15 실행 기준)

## 리스크·미결정

| 항목 | 상태 | 비고 |
|------|------|------|
| `ORDER_CANCELLED` 이벤트가 발행되지 않음 | 확정 | `OrderCancelledHistoryPayloadMapper`는 있으나 `@TrackHistory(ORDER_CANCELLED)`를 붙인 곳이 없다. 발행 코드는 처음부터 없던 것이 아니라 2026-01-24 병합 커밋 `23face20`에서 빠졌다 — `7a2e8773`이 `InventoryCanceledConsumer`에 붙였고, 병합 부모 한쪽에만 남아 있었다. 되살려도 로그에 주문 ID가 없어 어느 확정을 취소하는지 짝지을 수 없다([`audits/taste-vector/006`](../../audits/taste-vector/006-behavior-weight-semantics.md) B-2). 컨슈머·가중치 표의 분기는 유지한다(2026-09-05 결정). 되살릴지는 **baro-order 담당자·팀 결정** `[미정]` |
| ~~`quantity` 의미가 이벤트마다 다름~~ | **해소(2026-09-07)** | 취향 계산이 `quantity`를 더 이상 읽지 않아 의미 차이가 결과에 영향을 주지 않는다. 이 불일치가 수량 축을 뺀 근거 중 하나였다([`005`](../../audits/taste-vector/005-signal-and-weight-simplification.md) A-2). 같은 날 필드 자체를 수신·저장 양쪽에서 지웠다([`cross-cutting/003`](../../audits/cross-cutting/003-stale-comments-and-write-only-fields.md) B-1) |
| ~~같은 사용자의 갱신이 동시에 돌 수 있음~~ | **해소(2026-09-08)** | 취향 벡터를 저장하지 않고 요청 때 계산하게 되면서 겹칠 갱신 자체가 없어졌다 |
| 신규 사용자는 프로필이 늦게 생긴다 | 확정(설계 대가) | 검색을 뺐으므로 주문·장바구니로 서로 다른 상품 3개가 쌓여야 프로필이 생긴다. 그전까지 개인화 추천은 빈 배열(200)이다. 상품 조회 이벤트를 받으면 풀리지만 발행 모듈 변경이 필요하다 `[미정]` |
| ~~검색 상위 결과가 취향을 정한다~~ | **해소(2026-09-07)** | 검색을 취향 신호에서 뺐다. 이 리스크가 곧 제거 근거였다 — 사용자가 고른 상품이 아니라 검색 엔진이 상위에 올린 상품을 취향으로 삼고 있었다([`005`](../../audits/taste-vector/005-signal-and-weight-simplification.md) A-1) |
| 게스트 행동이 취향 벡터에 없음 | 확정(설계) | 로그인 후 병합 시에도 ADD 이벤트가 없어 이전 담기 이력은 영구 소실 |
| `X-User-Id`를 게이트웨이가 만들지 않음(prod) | 확정 | prod 게이트웨이의 `/ai-service/**` 라우트에 `AuthenticationFilter`가 없어 클라이언트가 보낸 헤더가 그대로 전달된다. **2026-09-08 부분 완화:** 컨트롤러가 헤더와 경로 변수를 대조해 다르면 403이다. 다만 헤더가 아예 없으면 막지 않아, 게이트웨이가 헤더를 넣는지 확인되기 전까지는 위조 여지가 남는다. 게이트웨이 소유자 확인 `[미정]` |
| 발행이 `@Transactional` 커밋 전인지 후인지 | 불확실 | `HistoryAspect`와 `@Transactional`의 어드바이저 순서가 지정돼 있지 않다. baro-order 소유자 확인 `[미정]` |
| 자동화 테스트 | 해소(2026-09-06, 보강 2026-09-15) | 비중 계산(`calculateEventWeight`)과 가중 평균(`blendIntoProfileVector`), 로그를 상품별로 묶어 취향을 만드는 경로(`computeProfile`, 저장소 mock)를 `UserProfileEmbeddingServiceTest`가 고정한다. 이벤트 소비·저장 경로는 자동화 테스트가 없다 — 2026-09-22에 로컬에서 한 번 수동으로 지나갔다(검증 시나리오 "수동 확인") |

## 재설계 반영 (2026-09-05)

아래 표는 **2026-09-05 재설계 시점의 Before/After 기록**이다. 그 뒤 다섯 행이 다시 바뀌었으므로 현행 값은 위 비즈니스 규칙 표를 본다 — "검색어 반영"은 2026-09-07에 신호 자체가 빠졌고, "수량 가중치"도 같은 날 삭제됐으며, "프로필 문서 필드"는 2026-09-08에 저장 자체를 그만둬 문서가 없다. "비중 0 행동"의 "경험 상품 모두에서 제외"는 담기 뒤 삭제한 흔한 경우에 지켜지지 않다가 2026-09-15에 상품 단위 집계로 실제로 성립하게 됐고, "값" 행의 유형별 5개는 2026-09-09에 유형 구분 없는 최근 10개로, 최소 로그 3개는 2026-09-15에 서로 다른 상품 3개로 바뀌었다(변경 이력 참고).

위 흐름·데이터 모델·비즈니스 규칙은 아래 변경이 **반영된 뒤**의 코드 기준이다. 감사 [`audits/taste-vector/001`](../../audits/taste-vector/001-profile-refresh-path.md) "승인 결과" 절에서 확정한 내용이며, 실제 반영 이력과 검증 결과는 [`audits/taste-vector/refactor-log.md`](../../audits/taste-vector/refactor-log.md)에 있다.

| 항목 | 이전 | 지금 |
|------|------|------|
| 프로필 벡터 계산 | 대표 텍스트(상품명 반복)를 Gemini로 임베딩 | 로그 상품의 `ProductDocument.vector`를 가중 평균 후 L2 정규화. Gemini 호출 없음 (당시 비중은 행동×수량×시간이었고, 시간 축은 2026-09-06, 수량 축은 2026-09-07에 삭제 — 아래 이력) |
| 검색어 반영 *(이 행은 2026-09-07에 무효가 됐다 — 검색 신호 자체를 제거)* | 검색어 텍스트를 대표 텍스트에 포함 | 검색 시점의 상위 결과 상품 최대 3개(`topProductIds`)의 벡터를 검색 비중으로 반영 |
| 비중 0 행동(삭제·취소) | 반복 1회로 포함, 경험 상품에도 포함 | 가중 평균·경험 상품 모두에서 제외 |
| 수량 가중치 | `max(1, quantity)` — 상한 없음 | `min(max(1, quantity), 5)` — 수량이 큰 로그 하나가 평균을 독차지하지 못하게 |
| 시간 가중치 | `3.0 × e^(−h/168)` — 주석("7일에 0.5배")과 달리 7일에 0.37배 | `3.0 × 2^(−h/168)` — 주석대로 7일에 정확히 0.5배 |
| 이벤트 종류 저장 | 컨슈머가 `"ADD"` 등 별도 문자열로 옮겨 적음 → 계산 쪽 비교값과 불일치 | 발행 측 `HistoryEventType` enum을 그대로 저장 |
| 선호 카테고리·카테고리 보너스 | 계산·저장하고 개인화 후보 검색에 +0.3 | 개인화 경로에서 삭제(유사 상품 경로도 2026-09-05 `vector-similarity` 라운드에서 삭제) |
| 프로필 문서 필드 | userId·벡터·lastUpdatedAt·source*LogIds 3종·sourceProductIds·preferredCategoryCode | userId·벡터·lastUpdatedAt·sourceProductIds |
| 비동기 실행 | 컨슈머 두 곳은 자기 클래스 호출이라 동기 실행 | 세 경로 모두 `UserProfileRefreshTrigger`를 거쳐 실제 비동기 (**2026-09-08에 비동기 자체를 없앴다** — 위 규칙 표 참고) |
| 컨슈머 내구성 | 역직렬화 보호·재시도 간격 없음, 재시도가 로그 중복 생성 | `ErrorHandlingDeserializer` + 1초 간격 2회 + 결정적 문서 ID |
| 갱신 빈도 제한 | 없음 | 두지 않음(Gemini가 빠져 필요 없어짐) |
| 값(행동 가중치·30일·5개·최소 로그 3개) | — | 전부 이전과 같다 |

**인덱스 정리가 필요하다.** `user_profile_embeddings`(2026-09-08)·`cart_event_logs`·`order_event_logs`(2026-09-09)·`search_logs`(2026-09-07) 넷 다 코드가 더 이상 쓰지 않으므로 **삭제만** 하면 된다. 새 `user_behavior_logs`는 앱이 뜰 때 자동으로 만들어지고, 옛 기록은 옮기지 않는다 — 30일 창이라 며칠이면 새 기록으로 찬다. 운영 데이터가 없는 dev 전제이며, 삭제는 사람이 직접 실행한다.

## 관련 문서

- [`vector-similarity-search.md`](../vector-similarity/vector-similarity-search.md) — 이 단위가 쓰는 벡터 검색·카테고리 상한 규칙
- [`keyword-search`](../keyword-search/product-search-and-autocomplete.md) — 상품 검색 API. 2026-09-07부터 이 단위와 코드 의존이 없다
- [`decisions/001-autocomplete-caching.md`](../../decisions/001-autocomplete-caching.md) — 추천 결과를 캐싱하지 않는 결정
- [`decisions/003-gemini-migration.md`](../../decisions/003-gemini-migration.md) — 임베딩 모델 선택 (차원은 2026-09-07에 768로 낮췄다 — [`audits/vector-similarity/003`](../../audits/vector-similarity/003-embedding-dims-and-candidate-multiplier.md))
- [`EMBEDDING_EXAMPLE.md`](../../EMBEDDING_EXAMPLE.md) — 비중 계산·벡터 생성을 실제 숫자로 따라간 예시
- [`product/glossary.md`](../../product/glossary.md) — 용어

## 변경 이력

| 날짜 | 변경 |
|------|------|
| 2026-09-22 | 가중 평균 계산을 로컬 ES·Kafka에서 확인 — 정확 검증 A1~A6·상대 검증 B1~B3 통과, 문서 ID 형식 확인. 게이트 변경으로 성립하지 않게 된 "사과만 담은 사용자 코사인 0.99" 절차를 이 검증으로 대체. 취향 계산 코드는 바꾸지 않았다 |
| 2026-09-15 | 감사 006 반영 — 장바구니 삭제가 같은 상품의 이전 장바구니 비중을 지우도록 상품 단위 집계(`aggregateByProduct`) 도입(주문 확정 비중은 유지), 계산 스킵 게이트를 로그 건수에서 서로 다른 상품 수로 변경(`MIN_TOTAL_LOGS_FOR_EMBEDDING` → `MIN_PRODUCTS_FOR_EMBEDDING`), `computeProfile` 테스트 5건 추가. `ORDER_CANCELLED` 미발행의 병합 이력을 리스크 표에 기록. 옛 비동기·다양화 문장 정정 |
| 2026-09-09 | 행동 로그 인덱스 `cart_event_logs`·`order_event_logs`를 **`user_behavior_logs` 하나로 통합**. 유형별 5건씩 읽던 것을 최근 10건 한 번으로 바꿔, 한쪽에 행동이 몰렸을 때 최근순이 깨지던 문제를 해소. 문서 ID에 도메인 접두어 추가 |
| 2026-09-08 | 취향 벡터를 미리 만들어 저장하던 방식을 폐기하고 개인화 추천 요청 시 계산으로 전환. `UserProfileRefreshTrigger`·`UserProfileEmbeddingDocument`·저장소·`AsyncConfig`와 `user_profile_embeddings` 인덱스 사용을 함께 제거. 가중치·평균 계산은 그대로 |
| 2026-09-04 | `embedding/profile-and-product-embedding.md`·`event-log/event-driven-log-pipeline.md`를 작업 단위 "취향 벡터"로 통합. 상품 임베딩은 `vector-similarity`로 이동 |
| 2026-09-04 | 타 모듈 발행부(`baro-shopping` 장바구니·`baro-order` 주문 확정)와 게이트웨이 전제를 전수 조사해 발행 측 규칙·리스크 추가 |
| 2026-09-05 | "승인된 재설계" 절 추가 — 프로필 벡터를 상품 벡터 가중 평균으로 계산, 선호 카테고리·보너스 삭제 (감사 001 승인 결과) |
| 2026-09-05 | 재설계 구현 완료. 흐름·데이터 모델·비즈니스 규칙·리스크 표를 새 동작으로 재작성하고, 해소된 결함 4건(가중치 문자열 불일치·`@Async` 자기 호출·디바운스 없음·삭제 상품 잔존)을 리스크 표에서 제거 |
| 2026-09-06 | 감사 002 반영 — 시간 감쇠 축 삭제(상수 3개·`calculateTimeWeight`), 비중은 행동 × 수량 두 축(0 또는 1~15). 가중치·가중 평균 단위 테스트 도입 |
| 2026-09-07 | 감사 005 반영 — **검색을 신호에서 제거**(`search_logs`·`SearchLogDocument`·`SearchLogRepository`·검색 경로의 로그 적재 전부 삭제)하고 **수량 축도 제거**. 비중은 행동 종류 하나로만 정해지며 범위가 0 또는 1~3이다. 신호 3종 → 2종, 가중치 2축 → 1축 |
