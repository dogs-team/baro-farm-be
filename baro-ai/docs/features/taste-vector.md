# 내 행동으로 어떤 상품을 추천하나

감자를 담고 우유를 주문하면 두 행동이 Kafka를 거쳐 행동 로그에 저장된다. 개인화 추천을 요청하는 시점에 서버가 최근 30일의 행동 중 최신 10건을 읽고 상품별 관심 비중을 계산한다. [취향 계산 코드](../../src/main/java/com/barofarm/ai/embedding/application/UserProfileEmbeddingService.java)

| 행동 | 취향 계산에 미치는 영향 |
|---|---|
| 장바구니에 담기 | 해당 상품의 장바구니 비중에 2를 더한다. |
| 수량 변경 | 장바구니 비중에 1을 더한다. |
| 장바구니에서 빼기 | 그 상품의 이전 장바구니 비중을 지운다. 구매로 쌓은 비중은 유지한다. |
| 주문 확정 | 주문 비중에 3을 더한다. |

비중이 남은 서로 다른 상품이 세 종류 이상이면 상품 벡터들을 일괄 조회한다. 벡터가 있는 상품을 각 비중만큼 반영해 합치고 정규화한다. 유효한 취향 벡터가 나오면 이를 기준으로 판매 가능한 상품을 검색하고, 취향에 반영된 상품 ID는 후보에서 제외한다. 취향을 만들 수 없으면 정상 응답에 빈 목록을 담는다. [가중치 계산 예시](../EMBEDDING_EXAMPLE.md) · [개인화 추천 서비스](../../src/main/java/com/barofarm/ai/recommend/application/PersonalizedRecommendService.java)

취향 벡터의 입력은 상품명 벡터와 행동 비중이다. 카테고리 코드는 개인화 후보를 고를 때 사용한다. 같은 코드에서 두 개까지 먼저 고르고, 개수가 부족하면 남은 후보로 채운다. [공통 후보 선택](../../src/main/java/com/barofarm/ai/recommend/application/VectorRecommendPipeline.java)

레시피 추천은 현재 장바구니를 읽는다. 오늘 감자를 장바구니에서 빼면 레시피 요청에서는 바로 빠지며, 개인화 추천은 삭제 이벤트가 행동 로그에 반영된 뒤 그 변화를 읽을 수 있다. [이벤트 및 API 계약](../specs/taste-vector/taste-vector-pipeline.md)
