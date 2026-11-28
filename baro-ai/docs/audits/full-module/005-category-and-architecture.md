# 바로팜 AI 모듈 구조 감사 (2026-12-07)

기능별 패키지 분리는 읽는 데 도움이 된다. 카테고리 개편을 막는 직접적인 문제는 쇼핑 식품 자격을 상품 문서와 구매 쿼리가 서로 다르게 판정한다는 점이다. 레시피의 모델 전송 타입과 애플리케이션 판정 타입도 서로 의존해 한쪽 변경이 다른 쪽으로 전달된다.

## 범위와 근거

`feature/recipe-ingredient-normalization`의 로컬 작업트리(기준 커밋 `8ea0e03c`)에서 서브에이전트 3개가 패키지·DDD(도메인 주도 설계)·enum, 포트·어댑터, SOLID를 각각 읽기 전용으로 검토했다. `src/main/java`의 90개 파일을 대상으로 패키지와 import를 집계하고 진입점부터 주요 호출을 추적했다. 기능별 분포는 recommend 23, search 21, review 21, event 6, log 3, embedding 3이며 공통·설정·기동 코드가 13개다. 리뷰는 타 팀 소유이므로 결과만 기록한다.

카테고리 두 사례는 로컬 빌드에서 Java 판정과 생성된 Elasticsearch 질의를 직접 실행했다. 아래 다른 항목은 소스와 테스트를 검토한 결과다. 이번 감사에서는 HTTP API·실행 중인 Elasticsearch·Kafka 장애를 재현하지 않았다.

## P1 · 쇼핑 카테고리 전환 전에 고칠 부분

| 입력과 재현 방법 | 관찰값 | 영향과 수용 조건 |
|---|---|---|
| 같은 판매 중 마늘 상품으로 `ProductDocument.isPurchasableFood()`를 호출해 카테고리 표시명만 ‘양파·마늘·파·생강’에서 ‘마늘’로 바꾼다. | `true → false` | 매대를 세분화한 정상 상품이 첫 추천에서 탈락한다. 같은 쇼핑 최하위 코드의 표시명 변경이 추천 자격을 바꾸지 않아야 한다. |
| 판매 중 토마토케첩의 카테고리를 ‘소스’로 두고 Java 식품 판정과 `ProductQueryFactory.purchaseCandidates`가 만든 `productCategoryName` 필터의 허용 목록을 읽는다. | 식품 판정 `true`, 쿼리의 소스 매대 포함 여부 `false` | 미커밋 ko-v2에서 장바구니 보유 후보가 될 수 있는 상품이 구매 후보에서는 검색 전에 빠진다. 같은 판매 상품을 담은 요청과 해당 판매 상품을 구매해야 하는 요청을 실제 Elasticsearch에서 짝으로 검증한다. |

기존의 매대명 목록과 ko-v2에서 추가된 가공 형태 분기가 서로 다른 자격 판정을 만든다. 쇼핑이 정한 카테고리의 식재료 자격과 코드를 상품 색인에 복제하고, 보유와 구매 후보가 동일한 필드를 읽게 한다. 동적으로 추가되는 매대명을 Java enum으로 옮기면 신규 매대마다 다시 배포해야 한다. [상품 판정](https://github.com/dogs-team/baro-farm-be/blob/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai/src/main/java/com/barofarm/ai/search/domain/ProductDocument.java) · [구매 필터](https://github.com/dogs-team/baro-farm-be/blob/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai/src/main/java/com/barofarm/ai/search/infrastructure/elasticsearch/ProductQueryFactory.java) · [당시 전환 실험](006-shopping-category-local.md)

## P1 · 리뷰 배치의 부분 실패

기존 베스트 리뷰 배치는 새 리뷰 ID 목록을 저장한 뒤 요약을 호출한다. 모델 실패는 빈 결과로 끝나고, 발행 실패는 비동기 콜백에서 기록된다. 10개의 ID가 다음 배치에도 같으면 교체율이 0이라 요약 호출을 건너뛴다. 후보 목록의 갱신 여부와 요약·발행의 완료 여부에 각각 재시도 기준이 필요하다. 담당자 검증은 첫 실행에서 모델 또는 발행을 실패시키고 같은 후보로 두 번째 실행을 돌려 누락된 단계가 복구되는지 확인하는 것이다. [목록 교체](../../../src/main/java/com/barofarm/ai/review/application/bestreview/BestReviewListService.java) · [모델 실패 처리](../../../src/main/java/com/barofarm/ai/review/application/summary/ReviewSummaryService.java) · [발행 결과 처리](../../../src/main/java/com/barofarm/ai/review/infrastructure/kafka/ReviewSummaryEventProducer.java)

## P2 · 도메인과 어댑터의 의존 방향

| 경계 | 확인한 구조 | 가장 작은 개선과 확인 방법 |
|---|---|---|
| 레시피 선택 | 애플리케이션이 Feign 클라이언트와 모델 어댑터 내부의 선택·보유 타입을 사용한다. 모델 어댑터는 반대로 고객 응답용 `EvidenceStep`을 프롬프트에 직렬화한다. ko-v2의 검증기 분리 후에도 공개 응답 필드 변경이 모델 입력을 바꿀 수 있다. | 선택·보유 결과는 레시피 유스케이스가 소유하고 HTTP·모델 전송 타입은 경계에서 변환한다. 같은 원문으로 공개 응답과 모델 입력 계약을 각각 검사한다. [서비스](https://github.com/dogs-team/baro-farm-be/blob/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai/src/main/java/com/barofarm/ai/recommend/application/RecipeRecommendService.java) · [모델 어댑터](https://github.com/dogs-team/baro-farm-be/blob/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai/src/main/java/com/barofarm/ai/recommend/infrastructure/llm/RecipeGrounding.java) |
| 상품 벡터 읽기 | search는 embedding의 벡터 생성기를 사용하고, embedding의 취향 계산은 search의 Elasticsearch 저장소에서 상품 벡터를 읽는다. 패키지 간 양방향 참조다. | 취향 계산의 입력인 ‘상품 ID 목록 → 벡터’만 읽기 계약으로 노출한다. 상세 조회와 색인 쓰기를 한꺼번에 새 인터페이스로 감싸지 않는다. [색인](https://github.com/dogs-team/baro-farm-be/blob/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai/src/main/java/com/barofarm/ai/search/application/ProductIndexService.java) · [취향 계산](https://github.com/dogs-team/baro-farm-be/blob/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai/src/main/java/com/barofarm/ai/embedding/application/UserProfileEmbeddingService.java) |
| 상세·개인화 추천 | 상세는 최하위 코드로 대체 상품을 거른다. 개인화는 같은 코드를 사용해 카테고리별 쏠림을 제한한다. 잎 분류를 늘리면 서로 다른 두 정책이 동시에 변한다. | 상세는 최하위 코드, 개인화 다양성은 기존 매대 수준을 기준으로 명시하고 같은 입력 벡터에서 각 순서를 확인한다. [상세 후보](https://github.com/dogs-team/baro-farm-be/blob/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai/src/main/java/com/barofarm/ai/search/application/VectorProductSearchService.java) · [개인화 순서](https://github.com/dogs-team/baro-farm-be/blob/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai/src/main/java/com/barofarm/ai/recommend/application/VectorRecommendPipeline.java) |
| 평가 진입점 | 골든셋의 `current`는 예전 `ProductIngredientNormalizer.PROMPT`를 읽지만 이 브랜치의 색인 경로는 `ProductIngredientIndexer`를 호출한다. | 과거 실험에 버전을 표시하고, 새 분류의 채택 평가는 실제 색인 진입점과 추천 API로 실행한다. [골든셋 입력](https://github.com/dogs-team/baro-farm-be/blob/d6ac4a37f72e08a3fa3f00865ad1f261ab9dce05/baro-ai/scripts/evaluation/goldenset/normalizer_prompts.py) · [색인기](https://github.com/dogs-team/baro-farm-be/blob/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai/src/main/java/com/barofarm/ai/search/application/ProductIngredientIndexer.java) |

## 폴더·DDD·enum·SOLID 판정

| 관점 | 판정 |
|---|---|
| 폴더·DDD | search·recommend·review처럼 기능부터 찾을 수 있다. 상품 Elasticsearch 문서가 저장 형식과 레시피 식품 자격을 함께 소유하는 부분은 분리할 이유가 있다. 반면 리뷰 교체율처럼 입력과 출력이 분명한 정책은 이미 독립적으로 시험할 수 있다. [교체 정책](../../../src/main/java/com/barofarm/ai/review/application/bestreview/BestReviewReplacementPolicy.java) |
| enum | 제한된 내부 판정 상태와 행동 가중치에 적합하다. 취향 계산의 switch 식은 새 행동 타입의 누락을 컴파일 단계에서 드러낸다. 외부 리뷰 이벤트는 미지원 값이 리스너에 들어오기 전 역직렬화에서 실패할 수 있어 ‘미지원 이벤트 다음 정상 이벤트’ 처리를 담당자와 검증할 필요가 있다. [행동 가중치](https://github.com/dogs-team/baro-farm-be/blob/954aaeb5440a9b57b050f903f2be38463cd1aa4d/baro-ai/src/main/java/com/barofarm/ai/embedding/application/UserProfileEmbeddingService.java) · [Kafka 역직렬화 설정](../../../src/main/java/com/barofarm/ai/config/KafkaConsumerConfig.java) |
| SRP(단일 책임) | 쇼핑의 분류 결정, 추천의 후보 선택, Elasticsearch 질의 조립은 변경 이유가 다르다. 식품 판정과 리뷰 완료 상태가 실제로 섞인 지점부터 나눈다. |
| OCP(확장) | 새 매대가 들어올 때마다 Java 허용 목록과 Elasticsearch 필터를 각각 수정하게 되는 구조가 우선 대상이다. 카테고리 데이터 추가만으로 보유·구매 경로가 함께 동작하는지 검사한다. |
| LSP(치환) | 확인한 코드에서 대체 구현이 호출자 계약을 깨는 사례는 특정하지 못했다. 단일 구현과 목 테스트만으로 모든 어댑터의 치환 가능성을 보증할 수 없다. |
| ISP(좁은 인터페이스) | 감정 판정은 소비자가 쓰는 `classify` 하나만 노출한다. 반면 벡터만 읽는 소비자에는 쓰기·삭제까지 포함한 Elasticsearch 저장소가 노출된다. [감정 분류 계약](../../../src/main/java/com/barofarm/ai/review/application/sentiment/SentimentClassifier.java) |
| DIP(의존 역전) | 감정 분류는 application이 계약을 소유하고 infrastructure가 구현한다. 레시피 선택과 취향 벡터 조회에서는 application이 구체 어댑터 타입을 참조한다. 변경이 예정된 이 경계에 먼저 포트를 둔다. [분류 구현](../../../src/main/java/com/barofarm/ai/review/infrastructure/sentiment/KeywordSentimentClassifier.java) |

## 적용 순서

카테고리 작업에는 식품 자격 통일, 상세·개인화 기준 분리, 실제 색인 경로의 회귀 평가를 포함한다. 레시피의 전송 타입과 벡터 읽기 포트는 관련 유스케이스를 바꿀 때 분리한다. 리뷰의 실패 복구는 리뷰 담당자와 독립 작업으로 검토한다. 이후 실제 구현과 검증 결과는 [쇼핑 분류 전환의 로컬 API 비교](006-shopping-category-local.md)에 기록했다.
