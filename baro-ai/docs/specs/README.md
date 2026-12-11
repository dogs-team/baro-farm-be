# Specs — 작업 단위별 기능 스펙

장바구니 레시피, 상품 검색 및 두 기능의 공용 설정을 다룬다. 기능을 수정할 때는 아래 계약과 테스트를 기준으로 확인한다. [코드 위치 안내](../features/README.md)

장바구니 레시피의 구조 변경은 [프롬프트 Java 선언](cart-recipe/java-prompts.md)에서 확인한다.

## 작업 단위 ↔ 코드 ↔ 외부 의존

| 작업 단위 (폴더) | 스펙 | baro-ai 코드 | 발행·호출하는 다른 모듈 | Kafka 토픽 · HTTP |
|------------------|------|--------------|--------------------------|-------------------|
| 레시피 등록 | [공개 등록과 재료명 추출](cart-recipe/recipe-registration.md) | `RecipeRegistrationService`, `IngredientExtractionService`, `RegisteredRecipeRepository` | 모델 호출, 원문 저장 | `POST /api/v1/recipes` |
| 장바구니 레시피 (`cart-recipe/`) | [Golden Set 평가 초안](cart-recipe/golden-set-evaluation.md) · [현재 요리의 부족 재료와 구매 상품 조회](cart-recipe/current-recipe-ingredient-lookup.md) · [식재료 동의어 사전](cart-recipe/ingredient-alias-dictionary.md) · [원문 검색과 근거 검증](cart-recipe/recipe-retrieval-evaluation.md) · [상품별 재료명과 구매 카드](cart-recipe/product-ingredient-search.md) | `RecipeRecommendService`, `RecipeAiService`, `RecipeRepository` | 쇼핑 장바구니와 상품 검색, 원문 검색 | 첫 추천 `GET`과 후속 `POST /recipes/{userId}/chat` |
| 키워드 검색 (`keyword-search/`) | [`product-search-and-autocomplete.md`](keyword-search/product-search-and-autocomplete.md) | [상품 검색과 색인](../features/README.md), `config.CacheConfig`·`KafkaConsumerConfig`(product 팩토리) | `baro-shopping` `ProductTransactionEventListener`(`AFTER_COMMIT`) | `product-events` 소비 / `GET /api/v1/search`, `/search/autocomplete` |
| 공유 인프라 (`cross-cutting/`) | [OpenAI 연동과 상품 색인 전환](cross-cutting/openai-dev-integration.md) | `config.LlmClientConfig`·`KafkaProducerConfig` 등, `build.gradle`, `application.yml` | — | — |
| review | (팀원 소유, 스펙 없음) | `review.*` | `baro-order` `ReviewEventProducer`, `baro-shopping` `ReviewSummaryConsumer` | `review-events` 소비 / `review-summary-events` 발행 |

공통 전제: baro-ai HTTP API는 `baro-gateway` `/ai-service/**`로만 들어온다. prod 라우트에는 인증 필터가 없어 `X-User-Id`는 클라이언트가 보낸 값이 그대로 전달된다(각 스펙 리스크 표 참고). 상세: [`product/platform.md`](../product/platform.md).

[종료 API와 기존 데이터 호환 계약](cross-cutting/recipe-search-focus.md)

## 관련 문서

- [`product/glossary.md`](../product/glossary.md) — 작업 단위별 용어
- [`product/mvp.md`](../product/mvp.md) — 작업 단위별 범위
