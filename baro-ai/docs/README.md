# 바로팜 AI 모듈

상품 검색과 장바구니 레시피를 제공한다. 코드를 처음 읽을 때는 질문별 시작 파일을 정리한 [기능 안내](features/README.md)에서 시작할 수 있다.

[로컬 도구 안내](../scripts/README.md)에서 원본 적재, 평가와 응답 확인에 쓰는 파일을 찾을 수 있다.

| 알아볼 내용 | 문서 |
|---|---|
| 후속 감사의 진행 상태와 다음 세션 시작 방법 | [재설계 10단계 인계](audits/full-module/010-redesign-handoff.md) |
| 키워드 검색, 자동완성, 상품 재색인 | [검색 계약](specs/keyword-search/product-search-and-autocomplete.md) |
| 장바구니로 요리와 부족 재료를 추천하는 과정 | [현재 레시피 추천](features/cart-recipe.md) |
| 레시피 기술 선택과 검증 | [6단계 설계](specs/cart-recipe/single-turn-recipe.md) · [v3 평가 자료](../data/cart-recipe/golden/v3/README.md) · [v2 선택 정책](decisions/005-cart-recipe-selection.md) · [예비 실행](audits/cart-recipe/022-single-turn-baseline.md) |
| 장바구니 확인과 추천·담기 확인 | [로컬 화면 실행](../scripts/local/README.md) · [요청과 검증 기준](specs/cart-recipe/single-turn-recipe-phase1.md) |
| 대표 상품의 카테고리와 재료명 | [상품별 실제 분류와 장바구니 재료 해석](product/catalog-categories.md) |
| 부족 재료에 맞는 상품이 연결되는지 검증한 결과 | [구매 카드 평가](reports/purchase-card-evidence.md) |
| 팀원 담당 리뷰 분석 | [리뷰 로드맵](REVIEW_ANALYSIS_PHASES.md) |

## 바로팜 AI 코드 구성

이 모듈에서 새 코드를 작성할 때는 먼저 기능을 고른다. 레시피 추천은 `recipe`, 상품 검색과 색인은 `search`, 재료명과 동의어 처리는 `ingredient`에서 시작한다. 이 기준은 바로팜 AI에만 적용한다. 팀원 담당 `review`와 리뷰 이벤트는 그대로 둔다.

기능 안에서 HTTP 요청은 `controller`, 처리 순서와 판단은 `service`, 검색과 저장은 `repository`가 맡는다. 외부 호출은 `client`, 요청·응답은 `dto`, 모델 출력 형식은 `schema`, 검색 문서는 `document`로 구분한다. 필요한 폴더만 만들고 클래스 이름에 대상과 역할을 드러낸다.

고정 지시문은 기능별 `prompt` 패키지의 Java 상수로 관리한다. [기능 안내](features/README.md)에서 현재 경로를 찾을 수 있다. 종료한 추천 실험과 예전 검색·추천 기록은 [실험 보관함](archive/README.md)에서 찾을 수 있다.

## 현재 데이터 흐름

상품 등록·수정 이벤트로 검색 문서를 갱신하고 OpenAI가 판매명과 매대에서 검색용 재료명을 추출한다. 레시피도 게시할 때 재료표와 조리 단계에서 같은 기준으로 이름을 추출한다. 장바구니 추천은 양쪽의 저장된 이름을 정확히 대조하고, 모델이 검색 후보 중 근거가 있는 원문을 고른다. [상품 색인](../src/main/java/com/barofarm/ai/search/service/ProductIndexService.java) · [레시피 색인과 추천](specs/cart-recipe/product-ingredient-search.md)

## 로컬에서 확인하기

저장소 루트에서 Java 21과 Gradle Wrapper를 사용한다. 전체 테스트는 `./gradlew :baro-ai:test --rerun`, 빌드는 `./gradlew :baro-ai:build`다. Elasticsearch 통합 테스트에는 Docker가 필요하다. 로컬 Docker에서 상품·레시피 추천은 18098, 쇼핑 API는 18083, Elasticsearch는 19200을 사용한다. 수집 원본과 쇼핑 상품은 각각 로컬 MySQL에 보관한다. 장바구니 화면 시안과 별도로 [실제 응답 확인 화면](http://127.0.0.1:18107/)에서 직접 요청할 수 있다. [Docker 환경 안내](../scripts/local/README.md)

별도의 모듈 테스트용 로컬 Compose는 Nori 분석기가 있는 Elasticsearch를 9201, Kafka를 9093 포트에 제공한다. 앱의 기본 포트는 8092다. [로컬 Compose](../docker/local/docker-compose.yml) · [런타임 설정](../src/main/resources/application.yml)

세부 API·이벤트는 [작업 단위별 스펙](specs/README.md), 저장 형식은 [인덱스 매핑](ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md), 설계 근거와 실험은 [결정 기록](decisions/README.md)과 [감사 기록](audits/README.md)에 있다. 문서를 추가할 때는 [문서 양식](templates/README.md)을 참고한다.
