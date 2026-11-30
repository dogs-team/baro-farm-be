# 비슷한 상품은 어떻게 고르나

사용자가 감자 상품의 상세 화면을 열면 서버는 해당 상품의 벡터를 읽는다. 이 벡터는 원상품명만 임베딩한 768개의 숫자다. 기준 상품 문서나 벡터가 없으면 빈 목록을 반환한다. [유사 상품 서비스](../../src/main/java/com/barofarm/ai/recommend/application/SimilarProductRecommendService.java)

1. Elasticsearch에서 판매 가능하고 벡터가 있는 상품을 대상으로 코사인 유사도를 계산한다. 기준 상품은 제외한다.
2. 요청한 개수만큼만 읽고 검색 결과를 유사도순으로 보여준다. 상위 세 상품이 모두 같은 카테고리여도 세 상품을 그대로 반환한다.

상세 추천과 개인화 추천은 `product`에서 상품명 벡터를 읽는다. 개인화 추천은 여러 분류를 보여주기 위해 카테고리별로 후보를 고른다. [개인화 추천](taste-vector.md) · [상품 상세 추천 1차](../specs/vector-similarity/vector-similarity-search.md#상품-상세-추천-1차)

## 검색 방식을 선택한 이유

기존 실험은 1만 개의 **1536차원 난수 벡터**에서 정확 검색의 p95를 7.4ms로 측정했다. 이 조건에서는 HNSW(근사 최근접 이웃을 찾는 그래프 인덱스)로 바꿀 지연 이득이 작아 정확 검색을 유지했다. 현재의 768차원 상품이나 별도 레시피 코퍼스에서 변경을 검토할 때는 실제 데이터로 관련성과 지연을 다시 측정해야 한다. [실험 조건과 결과](../decisions/004-script-score-over-knn.md) · [유사 상품 계약](../specs/vector-similarity/vector-similarity-search.md)
