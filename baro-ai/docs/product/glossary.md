# 용어집 — baro-ai

baro-ai 코드·문서에서 반복해서 쓰는 도메인 용어의 SSOT. 같은 개념을 문서마다 다른 말로 부르지 않기 위해 여기 기준으로 통일한다. 상품 검색과 장바구니 레시피 용어를 기능별로 정리한다.

## 언제 이 문서를 보는가

- 새 문서·스펙을 쓸 때 용어를 통일하고 싶을 때
- 코드의 변수·클래스명이 무슨 개념인지 처음 볼 때
- 포트폴리오·발표에서 한 기능을 어떤 이름으로 부를지 정할 때

## 공통

| 용어 | 의미 | 코드/문서 근거 |
|------|------|-----------------|
| 작업 단위 | baro-ai를 감사·문서·설명하는 기본 단위. 사용자가 수행하는 기능 | [`specs/README.md`](../specs/README.md) |
| 상태 필터 | 검색·자동완성이 공통으로 적용하는 `ON_SALE`·`DISCOUNTED`만 노출 조건 | `applyStatusFilter`, `buildBoolQuery` |
| 상품 상태 (ProductStatus) | `ON_SALE`·`DISCOUNTED`·`SOLD_OUT`·`HIDDEN`·`DELETED`. 판매자 수정으로만 바뀌고 재고 0이 자동으로 `SOLD_OUT`을 만들지 않는다 | `baro-shopping` `ProductStatus` |
| 카테고리 코드 | 고객이 같이 찾아볼 상품을 묶는 쇼핑 분류의 코드. 쇼핑 상품과 Elasticsearch 검색 문서가 같은 하위 카테고리를 참조한다. | [실데이터 적재기](../../scripts/data_setup/prepare_catalog.py) |
| `X-User-Id` | 장바구니 레시피 추천에서 게이트웨이가 전달하는 사용자 ID다. 서버는 경로의 사용자 ID와 대조한다. | [클라이언트 전제](platform.md) |
| Sentiment · 베스트 리뷰 | review 도메인(팀원 소유) 용어 — `POSITIVE`/`NEGATIVE`/`MIXED`, 매일 배치로 갱신되는 대표 리뷰 목록 | `Sentiment.java`, `BestReviewListDocument` |

## 장바구니 레시피 (`cart-recipe`)

| 용어 | 의미 | 코드/문서 근거 |
|------|------|-----------------|
| 도매 품목 | 이번에 수집한 원본 파일의 `품목` 열. 자료를 추적하고 판매 상품을 쇼핑 카테고리로 분류할 때 참고한다. 추천 요청은 판매명과 쇼핑 카테고리를 읽는다. | [상품·분류 예시](catalog-categories.md) |
| 구매 후보 | 부족한 재료의 이름이나 사전에 등록된 동의어로 찾은 판매 가능 상품. 판매 가능 여부와 원문 용도를 대조하며 손질 형태는 보장하지 않는다. | [구매 카드 계약](../specs/cart-recipe/product-ingredient-search.md) |
| 보유 재료 | 원문 재료와 장바구니 상품의 재료명이 같거나 사전에서 동의어로 연결되고 조리 용도도 맞는 재료. 수량 충족 여부는 별개다. | `CartIngredientMatcher` |
| 검색용 재료명 | 상품·원문을 각각 색인할 때 LLM이 추출하고 서버가 원문 근거를 확인한 이름. ‘햇감자 1kg’과 ‘감자 1개’는 ‘감자’로 연결된다. | [추천 흐름](../features/cart-recipe.md) |
| 레시피 후보 | 사용 가능한 장바구니 재료를 포함한 검색 원문 최대 세 편. 사용자가 요리 선호를 명시하면 재료 순위와 어휘 순위를 결합한다. | [레시피 흐름](../features/cart-recipe.md) |
| 부족 재료 | 선택된 원문의 재료와 장바구니의 대조 결과. 보유 여부가 불확실하면 구매 검색을 생략한다. | `RecipeRecommendResponse.ingredientMatches` |
| 장바구니 스냅샷 (CartInfo) | `baro-shopping` `GET /api/v1/carts`가 `ResponseDto`로 감싸 주는 장바구니. 항목 정보는 조회 시점 재조회, 실패 시 한글 폴백 문자열 | `CartClient`, `baro-shopping` `CartItemInfo` |

## 키워드 검색 (`keyword-search`)

| 용어 | 의미 | 코드/문서 근거 |
|------|------|-----------------|
| 색인 경로 | `product-events` 수신 → 기존 문서 조회 → `product` 저장 | `ProductEventConsumer`, `ProductIndexService.indexProducts`(묶음) |
| 재색인 | 상품을 `baro-shopping`에서 페이지 단위로 다시 읽어 색인하는 관리 작업. 매핑을 바꿔 인덱스를 새로 만든 뒤 채울 때 쓴다. 관리 토큰이 필요하고, 인덱스 삭제·생성은 사람이 한다 | `ProductReindexService`, `POST /api/v1/search/admin/reindex` |
| 상품 이벤트 | `baro-shopping`이 생성·수정·삭제 트랜잭션 커밋 후 발행하는 `PRODUCT_CREATED/UPDATED/DELETED`. 키 없음, 수정은 diff 없이 항상 발행 | `ProductTransactionEventListener`, `ProductEventProducer` |
| 정확 매칭 | `match_phrase` 절(slop·boost: `keyword-search` 스펙) | `applyExactMatch` |
| 일반 매칭 | 검색어를 분석한 단어 중 하나 이상이 일치하면 점수를 준다. 가중치는 상품 검색 스펙을 따른다. | `applyNormalMatch` |
| 오탈자 매칭 | `productName.word`(띄어쓰기 단위 text) 대상 fuzzy 절. 단어마다 한 글자 오타를 허용한다(길이 조건·boost: `keyword-search` 스펙) | `applyFuzzyMatch` |
| 자동완성 접두어 | `edge_ngram`으로 색인한 상품명 조각. 상품 문서의 `productName.ac` 서브필드에 들어 있고(2026-09-08 통합, 그전에는 별도 인덱스), 조회는 확장 없이 `match`(`operator=and`)로 찾는다(길이 범위: `keyword-search` 스펙) | `autocomplete-analyzer.json`, `ProductDocument.productName`, `ProductAutocompleteService.autocomplete` |
| 자동완성 캐시 | 자동완성 결과를 인스턴스 안에서만 잠시 기억하는 Caffeine 로컬 캐시(크기·TTL: [`keyword-search` 스펙](../specs/keyword-search/product-search-and-autocomplete.md) 비즈니스 규칙) | `CacheConfig`, [`decisions/001`](../decisions/001-autocomplete-caching.md) |

## 예시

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
