# 지난 검색·추천 실험

이곳의 수치와 구현 설명은 실험 당시의 기록이다. 현재 코드의 시작점은 [기능 안내](../features/README.md), 최근 검증 결과는 [감사 목록](../audits/README.md)에서 확인한다.

| 찾는 내용 | 당시 기록 |
|---|---|
| 상품 색인과 재료명 추출 | [색인 경로](search/001-index-path.md) · [재료명 지시문](search/002-llm-prompt-tuning.md) · [변경 이력](search/refactor-log.md) |
| 초기 레시피 생성과 점수 계산 | [지시문 조정](recommend/001-llm-prompt-tuning.md) · [점수 계산](recommend/002-recipe-scoring.md) · [변경 이력](recommend/refactor-log.md) |
| 종료한 개인화 상품 추천 | [취향 벡터 실험](taste-vector/) · [행동별 가중치](taste-vector/006-behavior-weight-semantics.md) |
| 종료한 유사 상품 추천 | [벡터 유사도 실험](vector-similarity/) · [분류 필터](vector-similarity/004-category-filter.md) |

현재 [상품 검색](../features/keyword-search.md)과 [장바구니 레시피](../features/cart-recipe.md)는 계속 사용한다. 종료한 상품 추천을 재현하려면 [당시 코드와 실행 도구](https://github.com/dogs-team/baro-farm-be/tree/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai)를 함께 확인한다.
