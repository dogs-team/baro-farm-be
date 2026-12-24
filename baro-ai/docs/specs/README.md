# Specs — 작업 단위별 기능 스펙

장바구니 레시피, 상품 검색 및 두 기능의 공용 설정을 다룬다. 기능을 수정할 때는 아래 계약과 테스트를 기준으로 확인한다. [코드 위치 안내](../features/README.md)

장바구니 레시피의 구조 변경은 [프롬프트 Java 선언](cart-recipe/java-prompts.md)에서 확인한다.

[v3 단일 추천 6단계](cart-recipe/single-turn-recipe.md)는 전체 장바구니와 필수 자연어를 사용한다. [통합 검증 기록](../audits/cart-recipe/040-integrated-live.md)에서 실제 측정 범위를 확인한다. [골든 셋](../../data/cart-recipe/golden/v3/README.md)은 오프라인 평가 전용이며 [입력 검증과 유료 호출 제한](cart-recipe/recommendation-evaluation-guards.md)을 적용한다.

[추천 입력과 평가 실행 검증](cart-recipe/redesign-safety.md)은 원문 인용, 사전 철회 접수와 게시 전 호출 한도, 통합 평가의 실행본과 비용 검사를 다룬다.

## 작업 단위 ↔ 코드 ↔ 외부 의존

| 작업 단위 (폴더) | 스펙 | baro-ai 코드 | 발행·호출하는 다른 모듈 | Kafka 토픽 · HTTP |
|------------------|------|--------------|--------------------------|-------------------|
| 장바구니 레시피 (`cart-recipe/`) | [현재 단일 추천](cart-recipe/single-turn-recipe-phase1.md) · [6단계 설계와 실험](cart-recipe/single-turn-recipe.md) · [동의어 사전](cart-recipe/ingredient-alias-dictionary.md) · [구매 카드](cart-recipe/product-ingredient-search.md) | `RecipeRecommendService`, `RecipeAiService`, `RecipeRepository` | 쇼핑 장바구니, 상품과 공공 원문 검색 | `POST /api/v1/recommendations/recipes/{userId}` |
| 키워드 검색 (`keyword-search/`) | [`product-search-and-autocomplete.md`](keyword-search/product-search-and-autocomplete.md) · [상품 하이브리드 검색](keyword-search/product-hybrid-search.md) | [상품 검색과 색인](../features/README.md), `config.CacheConfig`·`KafkaConsumerConfig`(product 팩토리) | `baro-shopping` `ProductTransactionEventListener`(`AFTER_COMMIT`) | `product-events` 소비 / `GET /api/v1/search`, `/search/autocomplete` |
| 공유 인프라 (`cross-cutting/`) | [OpenAI 연동과 상품 색인 전환](cross-cutting/openai-dev-integration.md) | `config.LlmClientConfig`·`KafkaProducerConfig` 등, `build.gradle`, `application.yml` | — | — |
| review | (팀원 소유, 스펙 없음) | `review.*` | `baro-order` `ReviewEventProducer`, `baro-shopping` `ReviewSummaryConsumer` | `review-events` 소비 / `review-summary-events` 발행 |

공통 전제: baro-ai HTTP API는 `baro-gateway` `/ai-service/**`로만 들어온다. prod 라우트에는 인증 필터가 없어 `X-User-Id`는 클라이언트가 보낸 값이 그대로 전달된다(각 스펙 리스크 표 참고). 상세: [`product/platform.md`](../product/platform.md).

[종료 API와 기존 데이터 호환 계약](cross-cutting/recipe-search-focus.md)

## 관련 문서

- [`product/glossary.md`](../product/glossary.md) — 작업 단위별 용어
- [`product/mvp.md`](../product/mvp.md) — 작업 단위별 범위
