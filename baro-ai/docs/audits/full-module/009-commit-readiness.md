# 바로팜 AI 리팩터링 변경을 나눠 검토하는 순서

2026년 12월 23일 기준으로 72f1ca12 이후의 작업 파일을 조사했다. 먼저 고칠 문제 3건과 분리해 검토할 항목 3건을 기록했다. 이 문서는 커밋 제안이며 실제 변경을 스테이징하지 않았다.

이 문서의 지적 사항과 커밋 분할안은 당시 조사 기록이다. 항목별 처리 결과와 현재 작업 범위는 [상품 검색과 장바구니 추천 품질 계획](010-redesign-handoff.md)에서 확인한다. 아래 번호는 새 품질 검토 세션의 실행 순서와 무관하다.

## 범위

- 변경 331개는 수정 119개, 삭제 12개, 미추적 200개다. 소스와 테스트 125개, 스크립트 78개, 자료 57개, 문서 71개다. 이 문서 자체는 집계에서 제외했다.
- [감사 기준](../../templates/audit-checklist.md)에 따라 추천·재료 사전, 검색·공통 설정, 평가 도구는 독립적으로 읽기 전용 검토했다. 모듈 전체의 파일 목록과 의존성, 링크, 검증 결과를 대조했다. 331개 파일의 모든 경로를 분류했으며 모든 입력과 외부 시스템을 실행한 것은 아니다.
- 유지할 조건은 고정 쇼핑 카테고리, 기존 색인의 호환성, 리뷰 계약, 원문 판정과 실험 표본이다. 단일 POST 전환과 등록 API 삭제는 기존 사용자에게 영향을 주는 계약 변경이다.

## A. 각 단계가 끝나기 전에 해결할 문제

### A1. 04번에서 숫자와 불리언 요청을 거절할지 확정한다

높음 · API 계약. [요청 DTO](../../../src/main/java/com/barofarm/ai/recipe/dto/RecipeRequest.java#L7)가 문자열 변환을 허용한다. [컨트롤러](../../../src/main/java/com/barofarm/ai/recipe/controller/RecipeController.java#L43)는 변환 후 빈 값만 검사한다. 임시 사본의 RecipeCartIntegrationTest에서 정상 소유자와 빈 장바구니로 `{"query":123}`, `{"query":true}`를 각각 보내니 둘 다 200이었다. 문자열 전용 계약이면 DTO에 한정해 400을 반환하고 쇼핑·모델 호출이 없음을 테스트한다. 공유 Jackson 설정을 바꾸면 리뷰 모듈까지 영향을 줄 수 있다.

### A2. 06번에서 평가 비용과 기존 결과를 보호한다

높음 · 실행 안전성. [검색 평가기](../../../scripts/evaluation/evaluate_hybrid.py#L81)는 저장 벡터 비교와 별개로 앱 검색도 호출한다. 기본 3질의 × 5회이며 하이브리드가 활성화된 환경에서는 유료 임베딩이 발생할 수 있다. 마지막 write_text는 같은 이름의 파일을 덮어쓴다. 실행 전에 출력 경로와 유료 실행 여부를 확인하고, 모의 서버에서 기존 파일과 승인 없는 요청이 있을 때 호출 0회를 검증한다. 실제 결제나 비용 발생은 확인하지 않았다.

### A3. 10번에서 두 채점기의 성공 쌍 기준을 통일한다

중간 · 평가 재현성. [통합 채점기](../../../scripts/evaluation/cart_recipe/integrated_score.py#L150)는 사례 ID·반복 번호만 같으면 다른 입력을 같은 쌍으로 처리한다. 동일 키에 다른 문장을 넣어도 한 쌍으로 집계됐다. 키 중복은 덮어쓰며 비용이 null인 경우 합산 오류도 가능하다. [성과표 검사](../../../scripts/evaluation/cart_recipe/metrics.py)의 입력 지문과 중복 검사를 재사용하고 서로 다른 문장·장바구니, 중복, 미확인 요금을 반례로 추가한다. 현재 원본의 개발 요청 120회는 양쪽 입력이 일치했고 성공 47쌍과 비용도 재현됐다. 제품 API 영향은 없다.

## B. 별도 검토가 필요한 항목

1. [발행·추천 재설계 감사](008-redesign-review.md)의 A1~A5가 모두 해결됐다고 볼 근거는 없다. 모델이 감자를 인용하며 양파를 제외한 경우, 적재 시 인용 위치, 사전 철회 저장 실패, 재색인과 삭제 경합, 게시 전 모델 비용을 각각 재현한다. 정상 동의어 허용 범위와 실패 응답을 바꾸는 작업은 별도의 계약 결정으로 남긴다.
2. [상품 이벤트 처리](../../../src/main/java/com/barofarm/ai/search/consumer/ProductEventConsumer.java#L31)에는 정상 생성 뒤 종류가 null인 이벤트가 도착하면 저장 전인 앞선 건이 재시도에서 빠질 위험이 있다. 기존 코드에도 있던 경로다. 실제 유실은 확인하지 않았다. 저장 호출 순서와 최초 미저장 위치를 배치 실패 테스트로 확인한다.
3. Markdown 상대 링크를 별도 사본에서 단순 검사한 결과 파일이 없는 참조가 36곳이고 변경 문서에 10곳이 있었다. 이전 생성기와 삭제한 테스트, 로컬 전용 문서가 포함된다. 역사적 설명은 당시 커밋 링크로 보존하고 현재 안내는 유효한 파일로 바꾼다. 예전 문서 전체 수정은 이번 범위에서 제외한다.

## 근거와 확인 범위

- 미추적 파일을 포함하고 무시된 빌드 산출물을 제외한 사본에서 baro-ai 빌드와 Java 테스트 333개가 통과했다. A1의 추가 실패 테스트 2개는 별도 사본에서 실행했다.
- Java 01~04를 누적한 각 지점에서 testClasses가 성공했다. 02에 IngredientAliasRecommendationCases를 포함하면 새 레시피 타입이 없어 컴파일 오류 13개가 발생했다. 단계별 전체 통합 테스트는 아직 실행하지 않았다.
- Python은 별도 사본에서 평가 124개 중 122개, 로컬 도구 5개, 적재 36개가 통과했다. 과거 JAR과 실행 자료가 필요한 두 테스트는 건너뛰었고 기존 로컬 보관본에서 각각 통과했다. 골든 셋 100건과 성과표·원본 대조가 통과했다. 실제 모델과 운영 서비스는 호출하지 않았다.
- 05~10은 순서대로 누적해 Python 테스트를 확인했다. 05·06의 평가 테스트 46개, 07의 51개, 08의 73개, 09의 110개가 통과했다. 10은 위의 124개와 같다. 실제 각 커밋을 만들 때 재검증한다.

## 커밋 분할안

한 번에 한 묶음만 진행한다. 01~03은 기반, 04~05는 사용자 계약과 로컬 화면, 06~10은 실험 재현, 11~12는 문서다. 13~14는 이번 기능 커밋에서 제외한다. 아래 파일 목록은 조사 시점의 경로이며 후속 수정에 필요한 테스트는 해당 구현과 묶는다.

- 02의 상품 검색은 기본값과 임베딩 실패 시 키워드 대체를 함께 검증한다. 03에서 RecipeDocument와 선택 기능 설정 테스트를 같이 옮긴다.
- 04는 구 GET·채팅·등록 경로 제거와 단일 POST, 소유자 확인, 구매 카드, 새 클래스 지문 검사를 함께 반영한다. API 소비자의 전환 일정 확인 전에는 배포하지 않는다. 05까지 같은 검토 묶음으로 진행해 예전 화면이 남은 상태로 배포하지 않는다.
- 09는 과거 실행 파일의 해시를 읽는 Phase 5 검증 때문에 phase6/result.json을 먼저 포함한다. 10은 최종 판정과 새 실행기 연결을 검증한다. 11과 12의 링크는 두 묶음이 모두 적용된 뒤에도 확인한다.
- 13의 개인 이력서와 발표 자료는 별도 공개 범위를 결정한다. 14의 v1·v2는 이전 채점 자료이므로 삭제하지 않고 보관 여부를 결정한다.

<details>
<summary>01. 공통 LLM 오류 처리와 설정 정리 (7개)</summary>

- 수정 `src/main/java/com/barofarm/ai/AiApplication.java`
- 수정 `src/main/java/com/barofarm/ai/common/llm/LlmCallKind.java`
- 수정 `src/main/java/com/barofarm/ai/common/llm/LlmGateway.java`
- 수정 `src/main/java/com/barofarm/ai/config/LlmClientConfig.java`
- 수정 `src/main/java/com/barofarm/ai/config/SwaggerConfig.java`
- 수정 `src/test/java/com/barofarm/ai/common/llm/LlmGatewayTest.java`
- 수정 `src/test/java/com/barofarm/ai/config/LlmClientConfigTest.java`

</details>

<details>
<summary>02. 상품 색인·이벤트 처리와 하이브리드 검색 (38개)</summary>

- 수정 `src/main/java/com/barofarm/ai/config/CacheConfig.java`
- 수정 `src/main/java/com/barofarm/ai/config/KafkaConsumerConfig.java`
- 수정 `src/main/java/com/barofarm/ai/config/KafkaDeadLetterConfig.java`
- 수정 `src/main/java/com/barofarm/ai/search/client/ProductCatalogClient.java`
- 수정 `src/main/java/com/barofarm/ai/search/consumer/ProductEventConsumer.java`
- 수정 `src/main/java/com/barofarm/ai/search/controller/ProductReindexController.java`
- 수정 `src/main/java/com/barofarm/ai/search/controller/SearchController.java`
- 수정 `src/main/java/com/barofarm/ai/search/document/ProductDocument.java`
- 수정 `src/main/java/com/barofarm/ai/search/dto/CatalogProduct.java`
- 수정 `src/main/java/com/barofarm/ai/search/dto/ProductAutoCompleteResponse.java`
- 수정 `src/main/java/com/barofarm/ai/search/dto/ProductEvent.java`
- 수정 `src/main/java/com/barofarm/ai/search/dto/ProductIndexRequest.java`
- 수정 `src/main/java/com/barofarm/ai/search/dto/ProductSearchRequest.java`
- 수정 `src/main/java/com/barofarm/ai/search/dto/ProductSummaryResponse.java`
- 수정 `src/main/java/com/barofarm/ai/search/exception/SearchErrorCode.java`
- 수정 `src/main/java/com/barofarm/ai/search/repository/ProductQueryFactory.java`
- 수정 `src/main/java/com/barofarm/ai/search/repository/ProductQueryRepository.java`
- 수정 `src/main/java/com/barofarm/ai/search/repository/ProductSearchRepository.java`
- 수정 `src/main/java/com/barofarm/ai/search/service/ProductAutocompleteService.java`
- 수정 `src/main/java/com/barofarm/ai/search/service/ProductIndexService.java`
- 수정 `src/main/java/com/barofarm/ai/search/service/ProductIngredientIndexer.java`
- 수정 `src/main/java/com/barofarm/ai/search/service/ProductReindexService.java`
- 수정 `src/main/java/com/barofarm/ai/search/service/ProductSearchService.java`
- 수정 `src/main/resources/application.yml`
- 수정 `src/test/java/com/barofarm/ai/search/consumer/ProductEventConsumerTest.java`
- 수정 `src/test/java/com/barofarm/ai/search/controller/ProductReindexControllerTest.java`
- 수정 `src/test/java/com/barofarm/ai/search/service/ProductAutocompleteServiceTest.java`
- 수정 `src/test/java/com/barofarm/ai/search/service/ProductIndexAndSearchIntegrationTest.java`
- 수정 `src/test/java/com/barofarm/ai/search/service/ProductIndexServiceTest.java`
- 수정 `src/test/java/com/barofarm/ai/search/service/ProductIngredientIndexContractTest.java`
- 수정 `src/test/java/com/barofarm/ai/search/service/ProductReindexServiceTest.java`
- 수정 `src/test/java/com/barofarm/ai/search/service/ProductSearchServiceTest.java`
- 신규 `src/main/java/com/barofarm/ai/search/client/QueryEmbeddingClient.java`
- 신규 `src/main/java/com/barofarm/ai/search/service/HybridSearchService.java`
- 신규 `src/test/java/com/barofarm/ai/search/client/QueryEmbeddingClientTest.java`
- 신규 `src/test/java/com/barofarm/ai/search/repository/ProductQueryFactoryTest.java`
- 신규 `src/test/java/com/barofarm/ai/search/service/HybridSearchServiceTest.java`
- 신규 `src/test/java/com/barofarm/ai/search/service/ProductHybridSearchCases.java`

</details>

<details>
<summary>03. 재료 사전 갱신과 원문 근거 판정 (31개)</summary>

- 수정 `src/main/java/com/barofarm/ai/ingredient/controller/IngredientAdminController.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/dto/IngredientEvidence.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/dto/Review.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/listener/AliasChangeListener.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/repository/IngredientAliasRepository.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/schema/IngredientExtraction.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/AffectedAliasGroups.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/AliasChangeSignal.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/IndexCheckpoint.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/IngredientAdminService.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/IngredientAiService.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/IngredientAliasUpdateService.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/IngredientAliases.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/IngredientExtractionService.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/IngredientNames.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/ProductAliasChanges.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/PublishedIngredientAliases.java`
- 수정 `src/main/java/com/barofarm/ai/ingredient/service/RecipePublishService.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/document/RecipeDocument.java`
- 수정 `src/test/java/com/barofarm/ai/ingredient/controller/IngredientAdminControllerTest.java`
- 수정 `src/test/java/com/barofarm/ai/ingredient/listener/AliasChangeListenerTest.java`
- 수정 `src/test/java/com/barofarm/ai/ingredient/service/IngredientAliasUpdateServiceTest.java`
- 수정 `src/test/java/com/barofarm/ai/ingredient/service/IngredientExtractionServiceTest.java`
- 신규 `src/test/java/com/barofarm/ai/config/OptionalFeatureConfigTest.java`
- 신규 `src/test/java/com/barofarm/ai/ingredient/repository/IngredientAliasRepositoryTest.java`
- 신규 `src/test/java/com/barofarm/ai/ingredient/service/IndexCheckpointTest.java`
- 신규 `src/test/java/com/barofarm/ai/ingredient/service/IngredientAliasesTest.java`
- 신규 `src/test/java/com/barofarm/ai/ingredient/service/IngredientNamesTest.java`
- 신규 `src/test/java/com/barofarm/ai/ingredient/service/PublishedIngredientAliasesTest.java`
- 신규 `src/test/java/com/barofarm/ai/ingredient/service/RecipePublishServiceTest.java`
- 신규 `src/test/java/com/barofarm/ai/recipe/document/RecipeDocumentTest.java`

</details>

<details>
<summary>04. 장바구니 단일 POST와 원문 추천·구매 카드 (50개)</summary>

- 수정 `scripts/evaluation/cart_recipe/app.py`
- 수정 `src/main/java/com/barofarm/ai/recipe/client/CartClient.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/controller/RecipeController.java`
- 삭제 `src/main/java/com/barofarm/ai/recipe/controller/RecipeRegistrationController.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/dto/CartInfo.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/dto/CartItemInfo.java`
- 삭제 `src/main/java/com/barofarm/ai/recipe/dto/ChatRequest.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/dto/IngredientRecommendResponse.java`
- 삭제 `src/main/java/com/barofarm/ai/recipe/dto/RecipeCreateRequest.java`
- 삭제 `src/main/java/com/barofarm/ai/recipe/dto/RecipeCreateResponse.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/dto/RecipeRecommendReason.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/dto/RecipeRecommendResponse.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/exception/RecipeErrorCode.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/prompt/RecipePrompts.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/repository/RecipeRepository.java`
- 삭제 `src/main/java/com/barofarm/ai/recipe/repository/RegisteredRecipeRepository.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/schema/EvidenceField.java`
- 삭제 `src/main/java/com/barofarm/ai/recipe/schema/PurchaseGroup.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/schema/RecipeChoice.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/schema/RecipeInterpretation.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/service/CartIngredientMatcher.java`
- 삭제 `src/main/java/com/barofarm/ai/recipe/service/CurrentRecipeIngredients.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/service/RecipeAiService.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/service/RecipeChoiceValidator.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/service/RecipeRecommendService.java`
- 삭제 `src/main/java/com/barofarm/ai/recipe/service/RecipeRegistrationService.java`
- 수정 `src/main/java/com/barofarm/ai/recipe/service/RecommendationMetrics.java`
- 수정 `src/test/java/com/barofarm/ai/RetiredRecommendationRoutesTest.java`
- 삭제 `src/test/java/com/barofarm/ai/recipe/RecipeRegistrationIntegrationTest.java`
- 삭제 `src/test/java/com/barofarm/ai/recipe/service/CurrentRecipeIngredientLookupTest.java`
- 수정 `src/test/java/com/barofarm/ai/recipe/service/RecipeAiServiceTest.java`
- 수정 `src/test/java/com/barofarm/ai/recipe/service/RecipeRecommendServiceTest.java`
- 수정 `src/test/java/com/barofarm/ai/search/service/IngredientAliasRecommendationCases.java`
- 신규 `src/main/java/com/barofarm/ai/recipe/dto/RecipeRequest.java`
- 신규 `src/main/java/com/barofarm/ai/recipe/schema/SourceSelection.java`
- 신규 `src/main/java/com/barofarm/ai/recipe/service/CartIngredients.java`
- 신규 `src/main/java/com/barofarm/ai/recipe/service/RecipeConditionText.java`
- 신규 `src/main/java/com/barofarm/ai/recipe/service/RecipeInterpretationValidator.java`
- 신규 `src/main/java/com/barofarm/ai/recipe/service/RecipePurchaseService.java`
- 신규 `src/main/java/com/barofarm/ai/recipe/service/RecipeResponseAssembler.java`
- 신규 `src/test/java/com/barofarm/ai/recipe/RecipeCartIntegrationTest.java`
- 신규 `src/test/java/com/barofarm/ai/recipe/repository/RecipeRankingTest.java`
- 신규 `src/test/java/com/barofarm/ai/recipe/repository/RecipeRepositoryTest.java`
- 신규 `src/test/java/com/barofarm/ai/recipe/service/CartIngredientMatcherTest.java`
- 신규 `src/test/java/com/barofarm/ai/recipe/service/CartIngredientsTest.java`
- 신규 `src/test/java/com/barofarm/ai/recipe/service/RecipeConditionTextTest.java`
- 신규 `src/test/java/com/barofarm/ai/recipe/service/RecipeRecommendationFlowTest.java`
- 신규 `src/test/java/com/barofarm/ai/recipe/service/SingleTurnChoiceTest.java`
- 신규 `src/test/java/com/barofarm/ai/recipe/service/SingleTurnInterpretationTest.java`
- 신규 `src/test/java/com/barofarm/ai/recipe/service/SingleTurnPurchaseIntegrationTest.java`

</details>

<details>
<summary>05. 평가 공통 도구와 로컬 추천 화면 (11개)</summary>

- 수정 `docs/reports/recipe-response-viewer.html`
- 수정 `scripts/evaluation/cart_recipe/evidence.py`
- 수정 `scripts/evaluation/cart_recipe/metrics.py`
- 수정 `scripts/evaluation/cart_recipe/replay.py`
- 수정 `scripts/evaluation/cart_recipe/test_metrics.py`
- 수정 `scripts/evaluation/cart_recipe/test_replay.py`
- 수정 `scripts/evaluation/cart_recipe/test_safeguards.py`
- 수정 `scripts/evaluation/evaluate_baskets.py`
- 수정 `scripts/local/README.md`
- 수정 `scripts/local/response_viewer.py`
- 신규 `scripts/local/test_response_viewer.py`

</details>

<details>
<summary>06. 상품 하이브리드 검색 실험 (7개)</summary>

- 신규 `data/search/mackerel-gold-draft.csv`
- 신규 `data/search/mackerel-gold-review.md`
- 신규 `data/search/mackerel-hybrid-api.json`
- 신규 `data/search/mackerel-query-vectors.json`
- 신규 `data/search/mackerel-search-comparison.csv`
- 신규 `scripts/evaluation/evaluate_hybrid.py`
- 신규 `scripts/evaluation/verify_snapshot.py`

</details>

<details>
<summary>07. 조건 해석과 검증 실험 (9개)</summary>

- 신규 `scripts/evaluation/cart_recipe/ConditionProbe.java`
- 신규 `scripts/evaluation/cart_recipe/InterpretProbe.java`
- 신규 `scripts/evaluation/cart_recipe/condition_audit.py`
- 신규 `scripts/evaluation/cart_recipe/condition_compare.py`
- 신규 `scripts/evaluation/cart_recipe/interpret-v2.txt`
- 신규 `scripts/evaluation/cart_recipe/interpret.py`
- 신규 `scripts/evaluation/cart_recipe/interpret_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase2_review.py`
- 신규 `scripts/evaluation/cart_recipe/test_interpret.py`

</details>

<details>
<summary>08. 랭킹과 레시피 검색 비교 (23개)</summary>

- 신규 `data/cart-recipe/golden/phase3-dev-provisional.json`
- 신규 `data/cart-recipe/golden/phase4-dev-provisional.json`
- 신규 `data/cart-recipe/golden/phase4-es/blind0.json`
- 신규 `data/cart-recipe/golden/phase4-es/blind1.json`
- 신규 `data/cart-recipe/golden/phase4-es/blind2.json`
- 신규 `data/cart-recipe/golden/phase4-es/extra0.json`
- 신규 `data/cart-recipe/golden/phase4-es/extra1.json`
- 신규 `data/cart-recipe/golden/phase4-es/extra2.json`
- 신규 `scripts/evaluation/cart_recipe/RankingProbe.java`
- 신규 `scripts/evaluation/cart_recipe/integrated_ranking.py`
- 신규 `scripts/evaluation/cart_recipe/phase3.py`
- 신규 `scripts/evaluation/cart_recipe/phase3_review.py`
- 신규 `scripts/evaluation/cart_recipe/phase3_view.py`
- 신규 `scripts/evaluation/cart_recipe/phase4-requirements.txt`
- 신규 `scripts/evaluation/cart_recipe/phase4.py`
- 신규 `scripts/evaluation/cart_recipe/phase4_es.py`
- 신규 `scripts/evaluation/cart_recipe/phase4_es_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase4_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase4_view.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase3.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase3_review.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase4.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase4_es.py`

</details>

<details>
<summary>09. 선택·설명·구매 비교 실험 (58개)</summary>

- 신규 `data/cart-recipe/golden/phase5-brief/README.md`
- 신규 `data/cart-recipe/golden/phase5-brief/marks0.json`
- 신규 `data/cart-recipe/golden/phase5-brief/marks1.json`
- 신규 `data/cart-recipe/golden/phase5-brief/marks2.json`
- 신규 `data/cart-recipe/golden/phase5-brief/pick0.json`
- 신규 `data/cart-recipe/golden/phase5-brief/pick1.json`
- 신규 `data/cart-recipe/golden/phase5-brief/pick2.json`
- 신규 `data/cart-recipe/golden/phase5-brief/preference.json`
- 신규 `data/cart-recipe/golden/phase5-brief/report.json`
- 신규 `data/cart-recipe/golden/phase5-quote/README.md`
- 신규 `data/cart-recipe/golden/phase5-quote/controls.json`
- 신규 `data/cart-recipe/golden/phase5-quote/extra0.json`
- 신규 `data/cart-recipe/golden/phase5-quote/extra1.json`
- 신규 `data/cart-recipe/golden/phase5-quote/extra2.json`
- 신규 `data/cart-recipe/golden/phase5-quote/grouped.json`
- 신규 `data/cart-recipe/golden/phase5-quote/marks0.json`
- 신규 `data/cart-recipe/golden/phase5-quote/marks1.json`
- 신규 `data/cart-recipe/golden/phase5-quote/marks2.json`
- 신규 `data/cart-recipe/golden/phase5-quote/report.json`
- 신규 `data/cart-recipe/golden/phase5-reason/crossmarks0.json`
- 신규 `data/cart-recipe/golden/phase5-reason/crossmarks1.json`
- 신규 `data/cart-recipe/golden/phase5-reason/crossmarks2.json`
- 신규 `data/cart-recipe/golden/phase5-reason/marks0.json`
- 신규 `data/cart-recipe/golden/phase5-reason/marks1.json`
- 신규 `data/cart-recipe/golden/phase5-reason/marks2.json`
- 신규 `data/cart-recipe/golden/phase5-reason/results.json`
- 신규 `data/cart-recipe/golden/phase6/result.json`
- 신규 `scripts/evaluation/cart_recipe/ChoiceProbe.java`
- 신규 `scripts/evaluation/cart_recipe/phase5.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_brief.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_brief_preference.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_brief_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_final.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_final_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_grounding.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_quote.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_quote_controls.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_quote_grouped.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_quote_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_reason.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_reason_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_report.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase5_view.py`
- 신규 `scripts/evaluation/cart_recipe/phase5d.py`
- 신규 `scripts/evaluation/cart_recipe/phase5d_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase5d_shop.py`
- 신규 `scripts/evaluation/cart_recipe/phase5e.py`
- 신규 `scripts/evaluation/cart_recipe/phase5e_diagnose.py`
- 신규 `scripts/evaluation/cart_recipe/phase5e_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase5e_shop.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase5.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase5_brief.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase5_final.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase5_quote.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase5_reason.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase5d.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase5e.py`

</details>

<details>
<summary>10. 최종 비교와 통합 채점 (17개)</summary>

- 수정 `scripts/README.md`
- 신규 `data/cart-recipe/golden/integrated-live/marks0.json`
- 신규 `data/cart-recipe/golden/integrated-live/marks1.json`
- 신규 `data/cart-recipe/golden/integrated-live/marks2.json`
- 신규 `data/cart-recipe/golden/integrated-live/result.json`
- 신규 `data/cart-recipe/golden/phase6/marks0.json`
- 신규 `data/cart-recipe/golden/phase6/marks1.json`
- 신규 `data/cart-recipe/golden/phase6/marks2.json`
- 신규 `scripts/evaluation/cart_recipe/README.md`
- 신규 `scripts/evaluation/cart_recipe/integrated_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase6.py`
- 신규 `scripts/evaluation/cart_recipe/phase6_result.py`
- 신규 `scripts/evaluation/cart_recipe/phase6_score.py`
- 신규 `scripts/evaluation/cart_recipe/phase6_view.py`
- 신규 `scripts/evaluation/cart_recipe/test_integrated_live.py`
- 신규 `scripts/evaluation/cart_recipe/test_phase6.py`
- 신규 `scripts/evaluation/cart_recipe/test_probes.py`

</details>

<details>
<summary>11. 현재 기능 계약과 기술 결정 문서 (31개)</summary>

- 수정 `docs/ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md`
- 수정 `docs/README.md`
- 수정 `docs/decisions/README.md`
- 수정 `docs/features/README.md`
- 수정 `docs/features/cart-recipe.md`
- 수정 `docs/features/keyword-search.md`
- 수정 `docs/product/glossary.md`
- 수정 `docs/product/mvp.md`
- 수정 `docs/product/platform.md`
- 수정 `docs/specs/README.md`
- 수정 `docs/specs/cart-recipe/current-recipe-ingredient-lookup.md`
- 수정 `docs/specs/cart-recipe/golden-set-evaluation.md`
- 수정 `docs/specs/cart-recipe/ingredient-alias-dictionary.md`
- 수정 `docs/specs/cart-recipe/product-ingredient-search.md`
- 삭제 `docs/specs/cart-recipe/recipe-chat-preview.html`
- 삭제 `docs/specs/cart-recipe/recipe-registration.md`
- 수정 `docs/specs/cart-recipe/recipe-retrieval-evaluation.md`
- 수정 `docs/specs/cart-recipe/recommendation-flow-refactor-phase1.md`
- 수정 `docs/specs/keyword-search/product-search-and-autocomplete.md`
- 신규 `docs/decisions/005-cart-recipe-selection.md`
- 신규 `docs/decisions/006-cart-recipe-query.md`
- 신규 `docs/decisions/007-cart-recipe-condition-validation.md`
- 신규 `docs/decisions/008-cart-recipe-rag.md`
- 신규 `docs/specs/cart-recipe/single-turn-recipe-phase1.md`
- 신규 `docs/specs/cart-recipe/single-turn-recipe-phase2.md`
- 신규 `docs/specs/cart-recipe/single-turn-recipe-phase3.md`
- 신규 `docs/specs/cart-recipe/single-turn-recipe-phase4.md`
- 신규 `docs/specs/cart-recipe/single-turn-recipe-phase5.md`
- 신규 `docs/specs/cart-recipe/single-turn-recipe-phase6.md`
- 신규 `docs/specs/cart-recipe/single-turn-recipe.md`
- 신규 `docs/specs/keyword-search/product-hybrid-search.md`

</details>

<details>
<summary>12. 실험 감사 기록과 평가 보고서 (29개)</summary>

- 수정 `docs/audits/cart-recipe/020-recommendation-flow.md`
- 수정 `docs/audits/cart-recipe/refactor-log.md`
- 수정 `docs/audits/cross-cutting/refactor-log.md`
- 수정 `docs/audits/keyword-search/005-structure.md`
- 수정 `docs/audits/open-items.md`
- 수정 `docs/reports/바로팜 레시피 추천 평가.md`
- 신규 `docs/audits/cart-recipe/021-golden-set-pilot.md`
- 신규 `docs/audits/cart-recipe/022-single-turn-baseline.md`
- 신규 `docs/audits/cart-recipe/023-full-cart-baseline.md`
- 신규 `docs/audits/cart-recipe/024-live-baseline.md`
- 신규 `docs/audits/cart-recipe/025-interpretation-experiment.md`
- 신규 `docs/audits/cart-recipe/026-condition-validation.md`
- 신규 `docs/audits/cart-recipe/027-condition-generalization.md`
- 신규 `docs/audits/cart-recipe/028-ranking.md`
- 신규 `docs/audits/cart-recipe/029-ranking-review.md`
- 신규 `docs/audits/cart-recipe/030-preference-search.md`
- 신규 `docs/audits/cart-recipe/031-choice.md`
- 신규 `docs/audits/cart-recipe/032-server-ingredients.md`
- 신규 `docs/audits/cart-recipe/033-purchase-intent.md`
- 신규 `docs/audits/cart-recipe/034-elasticsearch.md`
- 신규 `docs/audits/cart-recipe/035-final-choice.md`
- 신규 `docs/audits/cart-recipe/036-personalized-reason.md`
- 신규 `docs/audits/cart-recipe/037-brief-reason.md`
- 신규 `docs/audits/cart-recipe/038-direct-quote.md`
- 신규 `docs/audits/cart-recipe/039-final-decision.md`
- 신규 `docs/audits/cart-recipe/040-integrated-live.md`
- 신규 `docs/audits/full-module/007-duplication-and-documentation.md`
- 신규 `docs/audits/full-module/008-redesign-review.md`
- 신규 `docs/audits/keyword-search/004-hybrid-search.md`

</details>

<details>
<summary>13. 보류 — 개인 포트폴리오와 하네스 제안 (10개)</summary>

- 신규 `docs/reports/cart-recipe-harness-proposals.md`
- 신규 `docs/reports/cart-recipe-page-guide.md`
- 신규 `docs/reports/cart-recipe-pages.html`
- 신규 `docs/reports/cart-recipe-pages.pdf`
- 신규 `docs/reports/cart-recipe-portfolio.md`
- 신규 `docs/reports/cart-recipe-resume-topics.html`
- 신규 `docs/reports/cart-recipe-resume-topics.pdf`
- 신규 `docs/reports/cart-recipe-resume.html`
- 신규 `docs/reports/cart-recipe-resume.pdf`
- 신규 `docs/reports/cart-recipe-review-prompt.md`

</details>

<details>
<summary>14. 보류 — 폐기한 평가 방식의 입력과 판정 자료 (10개)</summary>

- 신규 `data/cart-recipe/golden/v1/inputs.json`
- 신규 `data/cart-recipe/golden/v1/labels.json`
- 신규 `data/cart-recipe/golden/v1/manifest.json`
- 신규 `data/cart-recipe/golden/v2/dev.json`
- 신규 `data/cart-recipe/golden/v2/final.json`
- 신규 `data/cart-recipe/golden/v2/labels.json`
- 신규 `data/cart-recipe/golden/v2/lock.json`
- 신규 `data/cart-recipe/golden/v2/offline-reader.json`
- 신규 `data/cart-recipe/golden/v2/plan.json`
- 신규 `data/cart-recipe/golden/v2/split.json`

</details>
