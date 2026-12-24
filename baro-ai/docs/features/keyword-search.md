# 상품이 검색 결과에 나오기까지

‘제주 햇감자 1kg’을 등록하면 쇼핑 서비스의 상품 이벤트를 받아 Elasticsearch에 검색 문서를 만든다. 상품명으로 한국어 검색과 자동완성을 제공한다. 상품의 쇼핑 분류와 판매 상태도 색인한다. [상품 이벤트 처리](../../src/main/java/com/barofarm/ai/search/consumer/ProductEventConsumer.java)

| 요청 | 동작 |
|---|---|
| 상품 검색 | 입력한 문구, 한국어 형태소, 오탈자 일치에 서로 다른 가중치를 준다. 판매 상태, 선택한 카테고리와 가격 범위를 적용해 관련도순으로 상품을 돌려준다. |
| 검색창 자동완성 | 입력한 접두어로 후보를 찾는다. 동일한 입력과 요청 크기의 결과를 로컬 캐시에 최대 5분 보관한다. |
| 부족 재료 상품 검색 | 레시피의 재료명과 사전에 등록된 동의어로 판매 상품을 찾는다. 서버가 판매명과 조리 용도를 확인해 재료별로 최대 두 개를 고른다. |
| 관리용 재색인 | 쇼핑 서비스의 상품 목록을 한 요청에 한 페이지씩 읽어 상품 문서를 갱신한다. 운영자가 다음 페이지 유무를 확인할 수 있다. |

상품 검색은 ‘무엇을 살 수 있는가’에 답한다. 장바구니 레시피 검색은 ‘어떤 원문 요리를 이 장바구니로 만들 수 있는가’에 답하므로 문서 단위와 평가 기준이 다르다. [상품 검색 계약](../specs/keyword-search/product-search-and-autocomplete.md) · [장바구니 레시피 검색 계약](../specs/cart-recipe/recipe-retrieval-evaluation.md)

## 상품 저장과 실패 확인

상품 생성 A 다음에 종류가 없는 B가 오면 [상품 이벤트 수신부](../../src/main/java/com/barofarm/ai/search/consumer/ProductEventConsumer.java)는 A부터 저장한다. 저장에 실패하면 묶음의 첫 위치를 알리고 성공하면 B의 위치를 알린다. 빈 값이나 본문 누락을 건너뛰는 동작은 유지한다. 변환에 실패한 원본까지 실패 토픽에 남는다고 가정하지 않는다.

[실패 토픽 발행부](../../src/main/java/com/barofarm/ai/config/KafkaDeadLetterConfig.java)의 `kafka.records.dead_lettered`는 발행 전에 증가한다. 발행 예외는 로그에 기록하고 반환하므로 이 수치만으로 전송 성공을 확인할 수 없다. [기존 스펙](../specs/keyword-search/product-search-and-autocomplete.md)과 애플리케이션 로그에는 `product-events.DLT`가 적혀 있지만 격리 브로커에서 확인한 실제 발행 대상은 `product-events-dlt`다. 기존 전송 대상과 실패 처리 설정을 유지한다.

재색인 응답의 `indexed`는 상품 건수다. [재료 추출](../../src/main/java/com/barofarm/ai/search/service/ProductIngredientIndexer.java)은 한 묶음에 같은 상품이 여러 번 나오면 마지막 상태 한 건만 `baro.product.ingredient`에 센다. 결과는 `outcome`으로 구분한다.

| 결과 | 의미 |
|---|---|
| `saved`, `unidentified` | 재료명을 저장했거나 미식별 판정을 저장했다. |
| `reused`, `missing_input` | 기존 판정을 재사용했거나 판매명 또는 분류명이 없어 추출하지 않았다. |
| `no_response`, `invalid_index` | 모델 응답이 없거나 상품 순번이 맞지 않아 묶음 전체를 건너뛰었다. |
| `invalid_quote`, `save_failed` | 재료명과 인용이 유효하지 않거나 저장을 확인하지 못했다. |
| `product_changed` | 추출 중 판매명이나 분류가 바뀌어 기존 응답을 저장하지 않았다. |

## 로컬 하이브리드 검색

`GET /api/v1/search`는 기본으로 키워드 검색을 제공한다. 로컬에서 하이브리드를 켜면 서버가 판매 가능한 키워드·벡터 후보를 각각 최대 50개 조회한다. 두 순위를 합산한 뒤 고유 상품 수를 기준으로 페이지를 만든다. 빈 검색어는 필터 목록을 반환한다. 임베딩 또는 벡터 검색이 실패하면 기존 키워드 목록과 총건수를 반환한다.

먼저 로컬 상품 색인의 모델과 벡터 생성에 사용한 판매명이 현재 도매 원본과 일치하는지 확인한다. 다음 명령은 기존 고정 카탈로그의 해시를 사용한다. 스냅샷이 바뀌면 해당 원본의 해시와 상품 CSV(쉼표로 열을 구분한 파일)를 지정한다.

```bash
python3 baro-ai/scripts/evaluation/verify_snapshot.py \
  --source-hash c3d8bb41500f4915d2172f9909ef4de5d1d57990ccfabe8635034ea1b8be2f09
```

검증한 Elasticsearch에 연결하는 로컬 앱에 `BARO_SEARCH_HYBRID_ENABLED=true`와 `BARO_SEARCH_HYBRID_SOURCE_HASH=<검증한 해시>`를 전달한다. 임베딩에는 기존 `OPENAI_API_KEY`를 사용한다. 앱은 검색어 원문의 `SHA-256` 해시를 키로 성공한 벡터만 10분 동안 최대 1,000개 보관한다. 가격·페이지를 바꿔도 같은 원문은 재사용하며, 요청마다 상품 상태와 가격은 다시 조회한다. Micrometer의 `baro.search.embedding.calls`, `baro.search.embedding.tokens`, `baro.search.hybrid.fallback`에서 호출·토큰·복귀 건수를 확인한다. 복귀 지표는 실패 원인별로 집계한다.

다른 트래픽 없이 키워드 앱은 하이브리드를 끄고 비교 앱만 켜서 새로 시작한다. 두 앱의 Actuator metrics를 읽을 수 있어야 한다. 키워드 앱의 임베딩·복귀 지표가 변하면 결과를 폐기한다. 캐시 적중은 지표에 나타나지 않으므로 시작 설정도 확인한다.

먼저 실제 임베딩 단가를 `--usd-per-million`에 넣고 `--plan`으로 승인 범위와 지문을 확인한다. 기본 3질의, 5회 반복이면 기준 순위 3회와 두 앱 30회까지 합쳐 검색 33회를 예약 대상으로 센다. 실제 과금은 임베딩 사용량에 따라 달라진다. 승인 파일 경로를 `BARO_EVAL_APPROVAL`로 지정하고 같은 인자에서 `--plan`만 빼고 실행한다. 확인 비용이 한도에 이르면 다음 검색을 중단한다. 중단 시 빈 출력 파일이 남을 수 있으므로 재실행은 새 승인과 새 경로를 사용한다.

 `evaluate_hybrid.py --help`에 따라 두 주소와 해시·결과 경로를 전달한다. 벡터 단독 지연은 저장한 검색어 벡터를 사용한 Elasticsearch 구간, 하이브리드 지연은 사용자 HTTP 요청 전체다. [기능 계약과 평가 근거](../specs/keyword-search/product-hybrid-search.md) · [비교 도구](../../scripts/evaluation/evaluate_hybrid.py)
