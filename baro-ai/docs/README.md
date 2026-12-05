# 바로팜 AI 모듈

상품 검색, 유사 상품·개인화 추천, 장바구니 레시피를 제공한다. 처음 보는 사람은 감자를 장바구니에 담는 예시로 네 기능을 설명한 [기능 안내](features/README.md)에서 시작할 수 있다.

| 알아볼 내용 | 문서 |
|---|---|
| 키워드 검색, 자동완성, 상품 재색인 | [검색 계약](specs/keyword-search/product-search-and-autocomplete.md) |
| 비슷한 상품을 찾는 기준 | [유사 상품](features/vector-similarity.md) |
| 장바구니·주문 행동으로 만드는 개인별 추천 | [취향 벡터](features/taste-vector.md) · [계산 예시](EMBEDDING_EXAMPLE.md) |
| 장바구니로 요리와 부족 재료를 추천하는 과정 | [현재 레시피 추천](features/cart-recipe.md) |
| 실제 장바구니로 첫 추천과 후속 채팅 확인 | [응답 확인 화면](reports/recipe-response-viewer.html) · [구현된 RAG 계약과 검증](specs/cart-recipe/recipe-retrieval-evaluation.md) |
| 대표 상품의 카테고리와 재료명 | [상품별 실제 분류와 장바구니 재료 해석](product/catalog-categories.md) |
| 부족 재료에 맞는 상품이 연결되는지 검증한 결과 | [구매 카드 평가](reports/purchase-card-evidence.md) |
| 팀원 담당 리뷰 분석 | [리뷰 로드맵](REVIEW_ANALYSIS_PHASES.md) |

## 현재 데이터 흐름

상품 등록·수정 이벤트로 검색 문서를 갱신하고 OpenAI가 판매명과 매대에서 검색용 재료명을 추출한다. 레시피도 게시할 때 재료표와 조리 단계에서 같은 기준으로 이름을 추출한다. 장바구니 추천은 양쪽의 저장된 이름을 정확히 대조하고, 모델이 검색 후보 중 근거가 있는 원문을 고른다. [상품 색인](../src/main/java/com/barofarm/ai/search/application/ProductIndexService.java) · [레시피 색인과 추천](specs/cart-recipe/product-ingredient-search.md)

장바구니와 주문 이벤트는 행동 로그에 저장한다. 개인화 추천 요청이 들어오면 로그에 나타난 상품의 벡터를 담기·주문 등의 비중에 따라 합친다. 레시피 요청은 쇼핑 서비스에서 사용자의 현재 장바구니를 별도로 읽는다. [취향 계산](../src/main/java/com/barofarm/ai/embedding/application/UserProfileEmbeddingService.java) · [레시피 서비스](../src/main/java/com/barofarm/ai/recommend/application/RecipeRecommendService.java)

## 로컬에서 확인하기

저장소 루트에서 Java 21과 Gradle Wrapper를 사용한다. 전체 테스트는 `./gradlew :baro-ai:test --rerun`, 빌드는 `./gradlew :baro-ai:build`다. Elasticsearch 통합 테스트에는 Docker가 필요하다. 로컬 Docker에서 상품·레시피 추천은 18098, 쇼핑 API는 18083, Elasticsearch는 19200을 사용한다. 수집 원본과 쇼핑 상품은 각각 로컬 MySQL에 보관한다. 장바구니 화면 시안과 별도로 [실제 응답 확인 화면](http://127.0.0.1:18107/)에서 직접 요청할 수 있다. [Docker 환경 안내](../scripts/localstub/README.md)

별도의 모듈 테스트용 로컬 Compose는 Nori 분석기가 있는 Elasticsearch를 9201, Kafka를 9093 포트에 제공한다. 앱의 기본 포트는 8092다. [로컬 Compose](../docker/local/docker-compose.yml) · [런타임 설정](../src/main/resources/application.yml)

세부 API·이벤트는 [작업 단위별 스펙](specs/README.md), 저장 형식은 [인덱스 매핑](ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md), 설계 근거와 실험은 [결정 기록](decisions/README.md)과 [감사 기록](audits/README.md)에 있다. 문서를 추가할 때는 [문서 양식](templates/README.md)을 참고한다.
