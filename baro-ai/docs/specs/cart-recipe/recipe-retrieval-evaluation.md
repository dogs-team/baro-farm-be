# 장바구니 레시피 API와 근거 평가

현재 장바구니에서 확인한 재료로 공개 레시피 원문을 찾고, 사용자의 조건에 맞는 한 편과 부족 재료의 구매 후보를 반환한다. 색인 시점과 정확 일치 기준은 별도의 [재료명 검색 계약](product-ingredient-search.md)에 정의한다.

> 상태: Implemented (원문 추천 API)
>
> MVP: In scope (로컬)
>
> 관련 BR: N/A

## 원본과 검색

수집 도구가 제공처·원본 ID, 재료표와 조리 단계를 원본 MySQL에 보존한다. 게시 도구는 검증된 원문으로 ES 스냅샷을 만들어 `recipe` 별칭을 연결한다. 장바구니는 쇼핑 서비스에서 최신 상품 ID를 읽고 해당 ID로 상품 ES의 판매 상태와 검색용 재료명을 확인한다. 상품 등록량·재료 표기·검색 알고리즘이 달라지면 같은 ID와 원문으로 다시 비교할 수 있다. [레시피 게시](../../../scripts/cartrecipe/import_source.py) · [인덱스 구조](../../ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md)

## 승인된 API와 응답

| 요청 | 동작 |
|---|---|
| `GET /api/v1/recommendations/recipes/{userId}` | 발화 없이 현재 장바구니로 원문을 검색한다. |
| `POST /api/v1/recommendations/recipes/{userId}/chat` | 현재 대화의 사용자 발화 목록 `messages`와 선택적 `currentRecipeId`를 받는다. 빈 목록이나 공백 발화는 400이다. 직전 요리에 대한 질문이면 그 원문을 다시 읽고, 다른 요리를 요청하면 직전 ID를 빼고 검색한다. |

두 요청 모두 `X-User-Id`가 없으면 400, 경로 사용자와 다르면 403이다. 재료를 집에 보유했다는 발화는 대화 조건에 포함하며 실제 장바구니 상품 ID를 부여하지 않는다. [컨트롤러](../../../src/main/java/com/barofarm/ai/recommend/presentation/RecommendationController.java)

서버는 선택된 후보의 ID·원문 재료 인용·조리 단계 번호를 대조한다. `source`, `instructions`, `evidenceSteps`는 원문에서, `answer`는 모델의 선택 응답에서 구성한다. `ingredientMatches`는 원문 재료별 상태를 나타낸다. 구매할 상품이 있는 재료만 `missingRecommendations[].products`에 실제 상품 ID가 들어간다. 원문의 재료 중 ‘핵심’ 여부를 확인할 수 없으면 기존 핵심 목록은 비운다. [응답 타입](../../../src/main/java/com/barofarm/ai/recommend/application/dto/RecipeRecommendResponse.java) · [응답 확인 화면](../../reports/recipe-response-viewer.html)

## 실패와 부분 성공

| 관측 결과 | 확인할 위치 |
|---|---|
| 장바구니가 비어 있다 | `EMPTY_CART`. 원문 선택을 호출하지 않는다. |
| 검색할 수 있는 상품이 없다 | 판매 상태, 가격, 상품별 재료명을 확인한다. |
| 재료로 검색했으나 후보가 없다 | `NO_RECIPE_MATCH`. 검색 후보 ID와 게시된 원문의 검색명을 대조한다. |
| 후보가 있으나 사용자 조건을 충족하지 않는다 | `NO_CONDITION_MATCH`. 조건과 해당 원문 근거를 대조한다. |
| 모델 응답의 ID·인용·단계가 유효하지 않다 | `GENERATION_FAILED`. 모델 출력과 서버의 검증 결과를 대조한다. |
| 구매 상품만 조회하거나 확인하지 못했다 | 확인된 원문과 재료는 반환하고 해당 구매 카드는 생략한다. |

## 비결정성을 검증하는 방법

평가 단위는 같은 장바구니와 대화다. 먼저 사람이 허용 원문 ID·제외 재료·근거 단계·허용 구매 상품 ID를 기록한다. 같은 상품군의 용량 변형이나 같은 대화에서 파생된 요청은 한 그룹에 두고 프롬프트 조정용과 최종 평가용 그룹을 구분한다.

| 평가 단계 | 기록할 값 | 예시 |
|---|---|---|
| 정규화 | 상품·레시피별 추출 이름과 근거 인용, 미확인 수 | 감자깡에 ‘감자’가 붙었는지, 찰옥수수 알에서 ‘옥수수’가 빠졌는지 확인한다. |
| 검색 | 후보 ID, 상위 3편에 들어온 정상 후보, 빠진 정상 후보와 오매칭 | “옥수수 제외”인데 옥수수 원물이 들어온 경우와 옥수수전분만 쓴 정상 후보가 빠진 경우를 따로 센다. |
| 원문 선택과 서버 수락 | 모델 선택 ID·근거, 서버가 수락한 ID 또는 보류 이유 | 정상 원문이 후보에 있었으나 잘못된 단계 번호를 반환했는지 구분한다. |
| 최종 노출 | 실제 API의 원문 ID·구매 상품 ID, 요청별 지연·호출 수·사용량 | 감자 카드에 과자가 노출됐는지, 검색한 정상 상품이 서버 검사에서 빠졌는지 확인한다. |

같은 조건으로 여러 차례 실행할 때 반복 횟수와 서로 다른 사례 수를 따로 기록한다. 적합한 원문이 없는 요청은 정상 후보를 찾은 비율의 분모에서 제외한다. 모의 모델 테스트는 서버의 검증 규칙을, 실제 API는 검색부터 최종 노출까지를 검사한다. [기존 모델 평가](../../audits/cart-recipe/011-openai-model-evaluation.md) · [기존 정규화 전후 비교](../../audits/cart-recipe/013-ingredient-normalization.md)
