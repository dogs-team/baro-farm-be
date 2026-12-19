# Cross-cutting Refactor Log

도메인에 속하지 않는 공유 인프라(`com.barofarm.ai.config`와 그 인프라를 쓰는 호출부)에서 근거 기반 성능 리팩토링(`baro-ai-performance-refactor.md`(당시 프로젝트 지침)) 이니셔티브로 실제 반영한 변경 이력이다. 무엇을 고쳤고 어떻게 검증했는지 날짜순으로 남긴다. 감사 결과 원본은 [`001-llm-call-infra.md`](001-llm-call-infra.md)에 있다.

## 2026-09-07 주석과 미사용 코드 정리

[감사 003](003-stale-comments-and-write-only-fields.md)의 A-1과 B-1~B-5를 반영했다.

### 왜 문제였나 (쉬운 말로)

**코드에 적힌 설명이 코드가 하는 일과 달랐다.** 며칠 전 "검색 기록으로 취향을 만들던 것"과 "수량을 곱해 관심도를 재던 것"을 지웠는데, 그 기능을 설명하던 문장이 다른 파일 열 곳에 그대로 남았다. 예를 들어 로그 문서의 수량 항목에는 "취향 가중치에 반영되고 최대 5로 제한된다"고 적혀 있었는데, 반영되지도 않고 5로 제한하는 코드는 이 모듈 어디에도 없다.

레시피 쪽은 더 헷갈렸다. 코드 주석은 "가공식품·생필품·주방용품·가전을 뺀다"고 하는데 실제 설정은 **과일 네 종류**만 뺀다. 이 쇼핑몰은 농산물만 팔아서 주방용품이라는 분류 자체가 없다. 같은 저장소의 다른 파일은 "과일류"라고 맞게 적어 둬서, 한 프로젝트 안에서 두 설명이 서로 달랐다.

**아무도 안 읽는 값을 계속 저장하고 있었다.** 장바구니에 뭘 담을 때마다 수량과 카테고리 코드를 검색 엔진에 적었는데, 그 값을 읽는 코드가 없다. 값이 남아 있으니 위의 틀린 설명도 따라다녔다.

**나갈 수 없는 오류 코드가 있었다.** 임베딩 실패용으로 "서버 오류 500"이 정의돼 있는데, 그 오류를 던지는 곳을 바로 옆 코드가 잡아서 없애 버린다. 화면까지 갈 길이 없다. 오류 코드 목록은 "이 API가 이런 실패를 돌려준다"는 약속으로 읽히므로, 갈 수 없는 코드가 섞이면 목록 전체를 믿기 어려워진다.

### 무엇을 바꿨나

- 사실과 다른 설명 열두 곳(코드 주석 열한 곳 + 스펙 계약 표 한 곳)을 현재 동작으로 고쳤다. 왜 그렇게 됐는지(무엇을 언제 왜 뺐는지)는 한 줄로 남겼다
- 읽는 곳이 없는 값 두 개(수량·카테고리 코드)를 저장·수신 양쪽에서 지웠다. 보내는 쪽은 계속 보내지만 모르는 항목은 무시하도록 돼 있어 받는 데 지장이 없다
- 상품 검색 조건이 여러 곳에 복제돼 있던 것을 한 곳으로 모았다 — 상품 목록 조회, 판매 상태 목록 두 가지다
- 갈 곳 없는 오류 코드를 지우고, 실패를 "벡터 없음"이라는 기존 표현 하나로 통일했다
- 생성되는 API 문서에 아무 영향이 없던 빈 설정 한 줄을 지웠다

### Before / After

| 항목 | Before | After |
|---|---|---|
| 사실과 다른 주석·문서 | 12곳 | 0곳 |
| 저장만 되고 안 읽히는 필드 | `quantity`·`categoryCode` | 없음 |
| 상품 인덱스 질의 조립 지점 | 2곳(`ProductSearchService`·`RecipeRecommendService`) | 1곳 |
| 판매 상태 목록 선언 | 3곳 문자열 | 값 1곳 + `@Query` 1곳(어노테이션 제약, 이유를 주석에 명시) |
| HTTP로 못 나가는 에러 코드 | 1종(`EMBEDDING_GENERATION_FAILED`) | 없음 |

### 변경 파일

`CartLogDocument`·`OrderLogDocument`·`LogWriteService`·`CartLogEvent`·`OrderLogEvent`·`CartEventConsumer`·`OrderEventConsumer`·`UserProfileEmbeddingDocument`·`PersonalizedRecommendService`·`RecommendationController`·`AsyncConfig`·`RecipeRecommendService`·`RecommendProperties`·`ProductSearchService`·`VectorProductSearchService`·`ProductDocument`·`ProductAutocompleteRepository`·`ProductEmbeddingService`·`SwaggerConfig`, `EmbeddingErrorCode` 삭제, `RecipeRecommendServiceTest` 갱신. 하네스 쪽은 지운 enum을 인용하던 `core-guardrails.md`·`harness-map.md` 두 줄.

### 검증

`./gradlew :baro-ai:test` 59건 통과. `grep -rn "getQuantity\|getCategoryCode" src/main`이 review를 빼면 0건인 것과, `검색`을 언급하는 주석이 전부 사실인 것을 확인했다.

### 남긴 것

`cart_event_logs`·`order_event_logs`를 재생성해야 옛 문서에 남은 두 필드까지 사라진다([`open-items.md`](../open-items.md) A-3에 이미 올라 있다).

review 소유 파일의 중복 설정 3건(`@EnableKafka` 중복, 본문이 빈 프로퍼티 설정 클래스 2개)은 사용자 지시대로 손대지 않고 [`open-items.md`](../open-items.md) B-7에 남겼다.

## 2026-09-04 모델 재시도와 응답 검증

**반영 항목**: [`001-llm-call-infra.md`](001-llm-call-infra.md) A-1(재시도)·A-2(구조화 출력)·B-1(관측). 테스트 인프라(C-3)·프롬프트 테스트(C-4)는 사용자 결정으로 제외.

### 왜 문제였나 (쉬운 말로)

**재시도.** 설정 파일에 "실패하면 3번까지 다시 시도"라고 적어 뒀는데, 이 설정은 Gemini 호출에 전혀 영향을 주지 않는 죽은 설정이었습니다. 처음 조사에서는 "그래서 재시도가 아예 안 된다"고 진단했는데, 구현 직전에 구글 라이브러리 내부를 다시 열어 보니 반대였습니다. 구글 라이브러리는 **아무 설정을 안 해도 스스로 5번까지 재시도**하고, 시도 사이 대기 시간을 최대 60초까지 늘립니다. 즉 재시도가 없는 게 아니라, 아무도 모르는 재시도가 걸려 있어 Gemini가 느려지면 한 번의 요청이 몇 분까지 늘어질 수 있는 상태였습니다. 이 정정은 [`001-llm-call-infra.md`](001-llm-call-infra.md) A-1과 [`ssoss-llm-comparison.md`](../ssoss-llm-comparison.md)에도 남겼습니다.

**응답 형식.** 서버는 Gemini 답을 정해진 형식(JSON)으로 읽는데, 지금까지는 "다른 텍스트는 절대 출력하지 마세요"라고 부탁만 했습니다. Gemini에는 형식을 강제하는 기능이 있고 이미 쓰는 라이브러리에 들어 있었는데 안 쓰고 있었습니다. 부탁만으로는 모델이 설명 문장을 앞에 붙이는 순간 파싱이 깨지고, 추천이 조용히 빈 목록이 됐습니다.

**기록.** 호출마다 토큰을 얼마나 썼는지, 몇 초 걸렸는지, 왜 실패했는지가 어디에도 남지 않아 "요즘 Gemini가 자주 실패한다"는 걸 로그를 뒤지지 않고는 알 수 없었습니다.

### 무엇을 바꿨나

- 재시도를 구글 라이브러리에 **명시적으로** 걸었습니다. 총 3번 시도, 대기 1초에서 시작해 최대 10초. Gemini가 응답하지 않아도 한 요청이 약 93초 안에 끝납니다(3 × 30초 + 대기). 죽은 설정은 삭제했습니다.
- 두 호출부(레시피 후보 생성·재료명 추출)에 JSON 스키마를 API 옵션으로 넘겨 형식을 강제했습니다. 프롬프트에 손으로 적어 둔 출력 예시 블록과, 라이브러리가 자동으로 덧붙이던 형식 지시문을 둘 다 걷어냈습니다(둘 다 스키마와 중복).
- `spring-boot-starter-actuator`를 추가해 Spring AI가 이미 갖춘 관측 훅을 켰습니다. 코드 변경 없이 `/actuator/metrics`에 토큰 사용량(`gen_ai.client.token.usage`)과 호출 시간·오류(`gen_ai.client.operation.duration`)가 노출됩니다. 노출 범위는 `health,metrics`로 좁혔습니다(기존 설정은 `*`였는데 actuator가 없어 죽어 있었음).

> 아래 표는 개발자 참조용이라 코드 식별자를 그대로 쓴다. 쉬운 설명은 바로 위 절에 있다.

### Before / After

| 항목 | Before | After |
|------|--------|-------|
| Gemini 재시도 | SDK 기본값(총 5회, 지연 1→60초) — 코드·설정 어디에도 안 적힘 | `HttpRetryOptions`(총 3회, 지연 1→10초)를 `LlmClientConfig`에서 명시 |
| 최악 응답 시간(호출 1회, Gemini 무응답) | 5 × 30초 + 최대 60초 지연 누적 | 3 × 30초 + 3초 |
| `spring.ai.retry.*` | yml에 있으나 무효 | 삭제 |
| 응답 형식 강제 | 프롬프트 문구 + `.entity()` 자동 지시문 | `GoogleGenAiChatOptions.responseMimeType/responseSchema` (API 레벨) |
| 프롬프트 형식 블록 | 레시피 프롬프트 18줄 JSON 예시 | 삭제 (필드 정의 절은 유지) |
| 토큰·지연·오류 지표 | 없음 | actuator 지표 2종 |
| API 응답 계약 | — | **변경 없음** |

### 변경 파일

- `config/LlmClientConfig.java` — `HttpRetryOptions` 추가, 상수 3개와 근거 주석
- `src/main/resources/application-prod.yml` — `spring.ai.retry` 블록 삭제, actuator 노출 범위 `health,metrics`
- `build.gradle` — `spring-boot-starter-actuator`
- `recommend/infrastructure/llm/RecipeCandidateGenerator.java` — `BeanOutputConverter` 상수, `.options(GoogleGenAiChatOptions...)`, `.content()` + `convert()`, 프롬프트 JSON 블록 삭제
- `search/infrastructure/llm/ProductIngredientNormalizer.java` — 같은 패턴 (temperature 0 유지)
- `docs/audits/ssoss-llm-comparison.md` — "재시도 0회" 결론 정정 문단

### 검증

- `./gradlew :baro-ai:compileJava :baro-ai:spotlessApply :baro-ai:checkstyleMain` 통과
- 자동화 테스트 없음(사용자 결정). 아래 수동 절차는 Gemini API 키와 로컬 기동이 필요해 **이 세션에서는 실행하지 못했다** — 사용자가 로컬에서 확인해야 한다:
  1. 재시도: `LlmClientConfig`의 재시도 대상에 404를 잠시 추가하고 `SPRING_AI_GEMINI_MODEL=no-such-model`로 기동 → 추천 API 1회 호출 → 로그에 같은 요청이 3번 찍히는지 확인 후 되돌린다
  2. 스키마: `org.springframework.ai: DEBUG` 로그의 요청 본문에 `responseMimeType`·`responseSchema`가 있고 응답이 JSON만인지 확인
  3. 지표: `curl localhost:8092/actuator/metrics/gen_ai.client.token.usage`
- 스키마 문자열은 Spring AI가 Jackson으로 `com.google.genai.types.Schema`에 담아 보내므로 `$schema`·`additionalProperties` 같은 미지원 키는 자동으로 떨어진다(바이트코드 확인). 다만 `type: "object"` 같은 값이 SDK enum으로 정상 역직렬화되는지는 실호출로만 확인 가능 — 위 2번 절차

### 남긴 것 · 알려진 제약

- **재시도 값(3회·1초·10초)은 잠정치** — 무료 티어 한도의 공식 수치를 못 얻어(rate-limits 문서가 모델별 표를 폐지) SDK 기본보다 짧은 최소치로 잡았다. AI Studio 콘솔에서 실제 한도 확인 후 조정. 커밋 전 사용자 확인 대상
- **레시피 스키마에 서버 계산 필드가 포함된다** — `RecipeCandidates`에서 만든 스키마에는 `usedOwnedIngredients`·`missingIngredientsCore`(서버가 덮어쓰는 값)도 들어간다. 프롬프트에 "빈 배열로 두라"고 적어 두었지만, LLM 응답 전용 DTO를 분리하면 스키마에서 빠진다 — 후속 후보
- 임베딩 호출이 같은 `Client` 빈을 쓰는지(재시도·타임아웃 적용 범위)는 미확인 — [`001-llm-call-infra.md`](001-llm-call-infra.md) 판단 항목 2번, `embedding` 도메인 라운드에서 확인

## 2026-09-05 의존성과 설정 정리

**반영 항목**: [`002-dependencies-config-and-dead-code.md`](002-dependencies-config-and-dead-code.md)의 A 2건·B 7건. **B-8(Elasticsearch 클라이언트 버전 고정 해제)은 반영하지 않았다** — 아래 "남긴 것" 참고. A-2(cart·order 역직렬화 방어)는 [`taste-vector/refactor-log.md`](../../archive/taste-vector/refactor-log.md)에서 이미 반영했고, 이번에는 B-6의 공통 메서드로 옮기기만 했다. 착수 시점 결정은 감사 문서의 "구현 결과 (2026-09-05)" 절에 있다.

### 왜 문제였나 (쉬운 말로)

**운영 지표가 한 줄도 수집되고 있지 않았다.** 배포 설정은 30초마다 우리 서버의 지표 주소를 긁어 가도록 돼 있는데, 정작 그 주소를 열어 두지 않아 계속 "그런 주소 없음"만 받고 있었습니다. 앞선 라운드에서 붙인 AI 호출 비용·지연 지표도 전부 서버 안에만 머물렀습니다. 이 이니셔티브의 남은 판단들(재시도 횟수, 앞단 관문의 5초 제한)이 죄다 "지표를 보고 정한다"를 전제로 하는데 그 지표가 도착하지 않고 있었던 셈입니다. 주소를 열었습니다.

**로그가 요청마다 네 줄씩 붙고, 응답 내용 일부가 그대로 남았다.** 운영 설정이 프레임워크 로그 세 종류를 상세 모드로 켜 두고 있었습니다. 요청 1건에 최소 4~5줄이 붙고, 그중 한 줄은 **응답 본문 앞부분을 그대로 기록**합니다. 그 본문에는 개인화 추천 결과와 장바구니 재료가 들어갑니다. 프레임워크 로그를 끄고, AI 요청 내용을 봐야 할 때만 **재배포 없이 켰다 끄는 손잡이**(actuator의 로그 레벨 변경)를 열어 뒀습니다.

**로컬에서 그냥 실행하면 뜨지 않는 서버였다.** 기본 프로필이 `local`로 지정돼 있는데 그 이름의 설정 파일이 없어서, 아무 설정 없이 실행하면 기동이 실패합니다. 문서가 "prod로 띄우세요"라고 안내하던 이유입니다. 게다가 설정 서버(Config Server) 클라이언트가 딸려 있어, 배포 환경에서는 그걸 끄는 환경변수 두 개를 따로 넣어 주고 있었고 로컬 안내에는 그게 없었습니다. 환경마다 달라지는 값은 이미 전부 환경변수로 주고 있어 프로필로 갈릴 것이 없었으므로, **설정 파일을 하나로 합치고** 쓰지도 않는 설정 서버·서비스 이름 조회(Eureka) 의존성을 걷어냈습니다. 이제 그냥 실행해도 뜹니다.

**빌드 파일이 실제와 다른 말을 하고 있었다.** 데이터베이스 관련 의존성(JPA·MySQL 드라이버)이 선언돼 있는데 이 서비스에는 테이블도 엔티티도 없습니다. 오히려 그것 때문에 "이 자동 설정을 끄라"는 예외 설정이 따로 필요했습니다. 검증 라이브러리도, 실제로는 켜지지 않아 쓰이지 않는 HTTP 클라이언트(OkHttp)도, 대상이 아예 없는 버전 강제 6줄도 남아 있었습니다. 읽는 사람이 매번 "이 서비스가 MySQL도 쓰나?"를 확인해야 했습니다. 전부 지웠습니다.

**빈 껍데기 파일 4개가 API 목록에 자리를 만들고 있었다.** 챗봇 관련 클래스 4개가 내용 없이 존재해서, 엔드포인트가 하나도 없는데도 Swagger 문서에 경로 접두사가 잡혔습니다. 목적이 아직 정해지지 않은 기능이고 그 기록은 스펙 문서가 이미 하고 있어, 코드는 지우고 문서만 남겼습니다.

**같은 설정 코드가 네 벌 있었고, 그중 하나만 방어가 돼 있었다.** 이벤트를 받는 설정이 종류마다 12줄씩 거의 같게 복사돼 있었습니다. 그래서 "깨진 메시지 한 건에 멈추지 않게" 하는 방어를 넣을 때 실제로는 상품 쪽에만 들어갔고, 나머지는 앞선 라운드에서 따로 손대야 했습니다. 공통 부분을 한 메서드로 모아 다음에 같은 방어를 넣을 때 한 곳만 고치면 되게 했습니다. 덧붙여 "믿을 수 있는 패키지" 설정이 네 곳에 있었는데, 바로 위에서 타입 헤더를 무시하도록 해 둔 탓에 **읽히지도 않는 설정**이었고 주석은 사실과 반대로 적혀 있어 함께 정리했습니다.

**같은 API가 성공할 때와 실패할 때 응답 모양이 달랐다.** 추천 API는 성공하면 값을 그대로 돌려주는데, 실패하면 공통 예외 처리기가 `{상태, 데이터, 메시지}` 형태로 감싸 보냅니다. 호출하는 쪽은 응답 모양만 봐서는 성공인지 실패인지 알 수 없었습니다. 검색 API가 이미 쓰고 있는 형태로 통일했습니다.

### 무엇을 바꿨나

- **운영 지표가 실제로 수집되게 했다** — 지표 주소를 열고, 로그 레벨을 런타임에 바꾸는 손잡이도 함께 열었다.
- **로그를 줄이고 개인 정보가 새는 경로를 닫았다** — 프레임워크 상세 로그 3종을 끄고, AI 요청 내용은 필요할 때만 켠다.
- **설정 파일을 하나로 합치고 안 쓰는 인프라 의존성을 걷어냈다** — 프로필 없이 그냥 실행하면 뜬다.
- **빌드 파일을 실제 스택과 맞췄다** — DB·검증·OkHttp·죽은 버전 강제 제거.
- **이벤트 수신 설정을 공통 메서드로 모으고, 빈 껍데기 4개를 지웠다.** 네 벌 중 세 벌(상품·장바구니·주문)만 합쳤다. 나머지 한 벌은 리뷰 기능 것이라 팀원 소유이고, 합치면 실패했을 때의 동작이 바뀌어 그대로 두었다. 그래서 읽히지도 않던 "믿을 수 있는 패키지" 설정도 그 한 곳에는 남아 있다. 중복 설정 줄은 줄었지만 설명 주석을 함께 보강해 파일 전체 길이는 171줄에서 192줄로 늘었다.
- **추천 API 응답을 검색 API와 같은 형태로 통일했다.**

아래 표는 개발자 참조용이다.

### Before / After

| 항목 | Before | After |
|------|--------|-------|
| A-1 지표 노출 | `include: health,metrics` — `/actuator/prometheus`가 404, ServiceMonitor가 30초마다 헛수고 | `health,metrics,prometheus,loggers` |
| A-2·B-6 컨슈머 팩토리 | 12줄짜리 팩토리 4벌, 역직렬화 방어는 product에만 | 공통 메서드 1개(product·cart·order). review 팩토리는 팀원 소유라 그대로 |
| B-6 신뢰 패키지 | `addTrustedPackages(...)` 4곳 + 사실과 반대인 주석 2줄 | 공통 메서드로 옮긴 3곳(product·cart·order)에서 삭제(타입 헤더를 무시하므로 읽히지 않던 설정). review 팩토리의 1곳은 팀원 소유라 남아 있다 |
| B-6 죽은 yml | `spring.kafka.consumer`의 역직렬화기·offset 3줄 | 삭제(`group-id`·`bootstrap-servers`만 유지) |
| 판단 3 그룹 이름 | `ProductEventConsumer`의 어노테이션 `search-service`가 팩토리 `ai-service`를 덮음 | 그 어노테이션 값만 삭제 → 팩토리가 정한 `ai-service`를 쓴다. cart·order·review 컨슈머는 어노테이션 값(`ai-service-cart` 등)이 팩토리 값과 같아 그대로 뒀다 |
| B-1 DB 의존성 | `starter-data-jpa`·`mysql-connector-j` + H2용 테스트 yml(키가 잘못 중첩돼 어차피 무효) | 삭제. 자동설정 제외 2줄은 유지(baro-common이 JPA를 끌어옴) + 이유 주석 |
| B-2 인프라 클라이언트 | `starter-config`·`eureka-client`·`@EnableDiscoveryClient`·`eureka.client.enabled: false` | 삭제 |
| B-3 빈 덮어쓰기 | `allow-bean-definition-overriding: true` | 삭제(이름 충돌을 기동 시점에 잡는다) |
| B-4 로그 | `org.springframework.web`·`DispatcherServlet`·`org.elasticsearch`·`org.springframework.ai`의 `DEBUG` 로그 | 루트 로거의 `INFO` 수준 적용. AI 로그는 `loggers`로 임시 상향 |
| B-5 응답 | 추천 3개 API가 날 값, 에러만 envelope | `ResponseDto<…>`로 통일 |
| B-7 죽은 의존성 | `feign-okhttp`(활성 속성 없어 미사용)·`starter-validation`(사용 0건)·swagger `force` 6줄(대상 없음)·`spring-dotenv`(`.env` 없음) | 삭제 |
| 판단 1 chat | 빈 컨트롤러·서비스·DTO 2개 | 패키지 삭제 |
| 판단 6 프로필 | `application.yml`(프로필 지정만) + `application-prod.yml` | `application.yml` 하나 |

### 변경 파일

**코드·설정 (7개 · 삭제 6)**

- `src/main/resources/application.yml` — `application-prod.yml` 내용을 흡수하고 위 표의 yml 변경 전부
- 삭제: `src/main/resources/application-prod.yml`, `src/test/resources/application-test.yml`, `chat` 패키지 4개 파일
- `build.gradle` — JPA·MySQL·validation·okhttp·dotenv·eureka·config 스타터, swagger force 6줄 삭제
- `AiApplication.java` — `@EnableDiscoveryClient` 삭제
- `config/KafkaConsumerConfig.java` — product·cart·order 팩토리 3개를 공통 메서드 하나로
- `search/infrastructure/event/ProductEventConsumer.java` — `groupId` 어노테이션 값·도달 불가 분기 삭제
- `recommend/presentation/RecommendationController.java` — 응답 3개를 `ResponseDto`로

**문서 (11개)**

- `audits/cross-cutting/002-*.md` — "구현 결과" 절
- `specs/taste-vector/*`·`specs/vector-similarity/*`·`specs/cart-recipe/*`·`specs/keyword-search/*` — envelope 문구, 설정 파일 경로
- `specs/README.md`·`specs/chat/chatbot.md` — chat 코드 없음
- `ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md`·`IMPLEMENTATION.md` — 설정 파일 경로·로컬 실행 절차
- `README.md`·`FEATURES.md`·`AGENTS.md` — chat 스텁 삭제 반영, 설정 파일·테스트 디렉터리 서술 (감사가 지정한 갱신 대상 목록에는 없었고 `spring-reviewer`가 찾았다)

### 검증

- `./gradlew :baro-ai:build` 통과 (컴파일 · spotless · checkstyle)
- `./gradlew :baro-ai:test`는 `NO-SOURCE` — 자동화 테스트가 없다
- `spring-reviewer` — Critical·High 0건. Medium·Low 4건은 전부 문서-코드 불일치(삭제한 `chat` 클래스를 "빈 클래스로 존재한다"고 서술하던 문서 3곳, `application-prod.yml`을 가리키던 Javadoc 1곳)였고 전부 반영했다. Feign이 Eureka 없이 동작하는 경로, 팩토리 4개의 그룹·offset·poll 값 보존, YAML 병합 누락 여부는 소스·바이트코드로 확인받았다
- `doc-reviewer` — 반드시 고칠 것 1건(`specs/README.md`가 삭제된 `application-*.yml` 글롭을 가리킴) 반영
- **기동 확인은 하나도 하지 못했다.** 이 라운드는 특히 기동으로만 드러나는 변경이 많다 — 프로필 제거, 의존성 6종 삭제, 빈 덮어쓰기 허용 해제, actuator 노출 변경이 전부 그렇다. 컴파일이 통과한 것과 서버가 뜨는 것은 다른 문제다

### 기동 확인이 필요하다 (사람이 직접 실행)

1. **프로필 없이 기동되는지** — `SPRING_PROFILES_ACTIVE` 없이 `./gradlew :baro-ai:bootRun`. Before: `local` 프로필로 떠서 실패. After: 기동
2. **빈 이름 충돌이 없는지** — B-3으로 덮어쓰기 허용을 껐으므로, 충돌이 있으면 `BeanDefinitionOverrideException`으로 기동이 실패한다(그게 목적)
3. **지표가 나오는지** — `curl localhost:8092/actuator/prometheus`가 200이고 `gen_ai_client_token_usage_total`이 보이는지
4. **로그 손잡이** — `curl -X POST localhost:8092/actuator/loggers/org.springframework.ai -H 'Content-Type: application/json' -d '{"configuredLevel":"DEBUG"}'` 후 추천 API 1회 → 요청 본문에 `responseSchema`가 있는지(001 검증 절차 2번). 확인 후 `{"configuredLevel":null}`로 되돌린다
5. **컨슈머 4개가 그대로 뜨는지** — `/actuator/beans`에 `*ListenerContainerFactory` 4개. 그룹 이름이 바뀌었으므로 상품 이벤트를 1건 발행해 색인되는지 확인
6. **추천 API 응답 모양** — `{"status":200,"data":…,"message":null}`인지

### 남긴 것 · 알려진 제약

- **B-8(Elasticsearch 버전 고정 해제)은 보류했다** — 고정을 풀면 클라이언트가 8.18.x로 올라가면서 `FetchSourceFilter.of`·`RangeQuery.Builder.field`·`Script.Builder.inline` 3곳이 컴파일에 실패한다. 마이그레이션은 작지만, 운영 Elasticsearch 9.1.2와의 호환을 인프라 담당자에게 확인하기 전까지 버전을 바꾸지 않기로 이미 정해 둔 항목이라 되돌렸다([`vector-similarity/001`](../../archive/vector-similarity/001-vector-search-and-diversity.md) 승인 결과). 고정 이유는 `build.gradle` 주석에 남겼다
- **B-5는 계약이 바뀌는 변경이다** — 추천 3개 API의 성공 응답이 `[...]`에서 `{"status":200,"data":[...],"message":null}`로 바뀐다. 호출하는 클라이언트·모듈은 저장소 전체에서 0건이다
- **컨슈머 그룹 이름이 바뀌었다** — 상품 이벤트 그룹이 `search-service`에서 `ai-service`로 바뀌므로 읽던 위치가 초기화된다. `latest`라 과거 이벤트는 건너뛴다. dev 모드라 문제없다는 사용자 확인을 받았다
- **review 소유 항목은 손대지 않았다** — `reviewEventConsumerFactory`(공통 메서드에서 제외), `KafkaProducerConfig`의 중복 `@EnableKafka`, `spring.kafka.producer` yml, `ReviewBatchController`의 응답 형식. 전부 팀원 확인 대상
- **C 항목은 손대지 않았다** — 설정 클래스 패키지 이원화(C-1) 등

## 2026-09-05 주석과 JavaDoc 정비

**감사에서 나온 항목이 아니다.** 리팩터 4라운드와 같은 시기에 `baro-ai/` 코드 전반의 주석을 다시 썼고, 어느 감사 문서도 이 변경을 지시하지 않았다. 별도 세션의 교차 검토에서 "어느 refactor-log에도 기록이 없다"는 지적을 받아 여기 남긴다.

### 왜 문제였나 (쉬운 말로)

**코드를 처음 보는 사람이 기댈 곳이 코드밖에 없습니다.** 이 저장소에는 자동화 테스트가 하나도 없어서, 어떤 기능이 무엇을 하는지 확인하려면 코드를 직접 따라 읽는 수밖에 없습니다. 인수인계와 포트폴리오 설명도 같은 코드를 근거로 삼습니다. 그래서 클래스·필드·메서드마다 설명을 달고 긴 메서드는 단계별로 구획을 나눠, 읽는 것만으로 흐름이 잡히게 했습니다.

**대신 두 가지가 딸려 왔습니다.** 첫째, 이 방식은 이 저장소의 주석 규칙이 "쓰지 말라"고 적어 둔 것들과 정면으로 부딪힙니다. 둘째, 주석을 다시 쓰는 과정에서 **사실과 달라지거나 근거가 사라진 곳**이 생겼습니다 — 동기로 도는 작업을 "비동기"라 적거나, 이 라운드에서 지운 인프라를 아직 쓰는 것처럼 적은 곳들입니다. 첫 번째는 규칙 쪽을 고쳐 정리했고, 두 번째는 스타일과 무관한 결함이라 하나씩 되돌렸습니다.

### 무엇을 바꿨나

- **코드만 읽어도 흐름이 잡히게 했다** — 클래스·필드·메서드에 Javadoc을 빠짐없이 달고, 긴 메서드 본문은 `// [1단계: …]` 구획으로 나눴다. record 컴포넌트는 `@param`으로 의미를 적었다.
- **규칙과의 충돌을 규칙 쪽에서 정리했다** — `java-comments.md`(당시 프로젝트 지침)의 "쓰지 않음" 목록(단순 `@param`/`@return`, 필드명과 겹치는 설명, Controller에서 Service 설명 반복, 자명한 1라이너 생략)과 어긋나는 방식이다. 사용자가 baro-ai에서는 이 스타일을 유지하기로 결정해 규칙에 baro-ai 예외 절을 명시했다. 다른 모듈에는 적용하지 않는다.
- **사실과 달라진 곳 10건을 되돌렸다** — 아래 표.

> 아래 표는 개발자 참조용이다. 쉬운 설명은 바로 위 절에 있다.

### Before / After

| 무엇 | Before (주석이 주장하던 것) | After |
|------|---------------|------|
| `updatedAt` | "상품이 바뀐 시각"이라 적었으나 발행 측은 `Instant.now()`를 보낸다 | 코드·문서 8곳 정정, 남은 한계는 [`open-items.md`](../open-items.md) B-11 |
| `CartClient` | "Eureka에 등록된 `shopping-service`" — Eureka 의존성은 이 라운드에서 삭제했다 | 실제 주소 결정 경로로 교체 |
| `script_score` | 11곳에서 native `knn`이라 불렀다. 아키텍처 문서는 "knn이 아니다"라고 명시하고 있었다 | 전부 정정 |
| 검색 로그 적재 | "비동기로 기록"이라 적었으나 `saveSearchLog`는 동기다(유일한 `@Async`는 프로필 갱신 트리거) | 3곳 정정 — 응답 시간에 포함된다는 점을 명시 |
| 다양화 기준 | "카테고리가 편중되지 않은"이라 적었으나 기준은 벡터 거리이고 카테고리 가산점은 삭제됐다 | 정정 |
| 다양화 비용 | "단일 패스로 빠르게 수렴, 지연 시간이 매우 낮다" — 실제는 topK회 반복이고 측정한 적 없다 | 연산량 서술로 교체 |
| 구조화 출력 | "100% 신뢰할 수 있는 JSON" | 파싱 실패 대비가 여전히 필요하다는 사실로 교체 |
| 역직렬화 실패 처리 | "컨테이너의 기본 에러 핸들러가 건너뛴다" — 실제로는 설정한 `DefaultErrorHandler`가 재시도 불가로 분류해 건너뛴다 | 메커니즘대로 교체 |
| `product-autocomplete` | 인덱스명을 `product_autocomplete`(밑줄)로 적었다 | 3곳 정정 |
| 검색 대상 필드 | "상품명, 설명, 카테고리 멀티 매치" — 설명 필드는 없고 텍스트 매칭은 `productName` 하나다 | 정정 |

**되돌리지 않은 것:** `LlmClientConfig`의 재시도 값 근거(SDK 기본 5회·60초 대비 3회로 줄인 이유)와 `decisions/001`·`002` 링크가 Javadoc으로 교체되며 코드에서 사라졌다. 사용자 판단으로 코드에는 복원하지 않는다 — 근거는 이 문서 2026-09-04 항목과 [`001-llm-call-infra.md`](001-llm-call-infra.md)에 남아 있다.

### 변경 파일

**코드** — `com.barofarm.ai` 아래 **`review`를 제외한 전 패키지**(`config`·`search`·`recommend`·`embedding`·`log`·`event` + `AiApplication`). 파일을 하나씩 세지 않는 이유는 실행 코드가 하나도 바뀌지 않았기 때문이다 — 전부 주석·Javadoc 추가·교체이고, `git diff`에서 주석 줄을 빼면 변경이 남지 않는다.

사실 정정(위 Before/After 표)이 실제로 닿은 파일은 아래 10개다.

- `search/application/ProductSearchService.java`·`presentation/SearchController.java` — 검색 로그가 동기임을 명시, 검색 대상 필드 정정
- `search/application/ProductIndexService.java`·`domain/ProductDocument.java`·`application/dto/product/ProductIndexRequest.java` — `updatedAt`의 뜻, 자동완성 인덱스명
- `search/infrastructure/elasticsearch/ProductAutocompleteRepository.java` — 인덱스명
- `recommend/infrastructure/client/CartClient.java`·`application/RecipeRecommendService.java` — Eureka 서술 삭제, 모듈명
- `recommend/application/VectorRecommendPipeline.java`·`SimilarProductRecommendService.java`·`PersonalizedRecommendService.java`·`MaxMinDiversityService.java` — `knn` 표기, 다양화 기준·비용
- `recommend/infrastructure/llm/RecipeCandidateGenerator.java` — 구조화 출력 서술
- `config/KafkaConsumerConfig.java` — 역직렬화 실패 처리 메커니즘

**문서 (2개)**

- `.claude/rules/java-comments.md` — baro-ai 예외 절 신설
- 이 문서 — 이 절

### 검증

- `./gradlew :baro-ai:build` 통과 (컴파일 · spotless · checkstyle)
- 동작 변경 없음 — 주석·Javadoc만 바뀌었고 실행 코드는 그대로다
- `grep`으로 `kNN`·`product_autocomplete`·`baro-cart`·Eureka 서술 잔존 0건 확인

## 2026-09-05 교차 검토 후 보완

**감사에서 나온 항목이 아니다.** 다른 세션이 5개 라운드를 통째로 다시 읽고 "한 라운드에서 고친 것이 같은 이유가 성립하는 다른 자리에는 적용되지 않았다"고 지적한 것들이다. 라운드를 단위별로 끊어 돌면 경계에 걸친 코드가 아무 라운드에도 안 잡힌다는 게 공통 원인이다.

### 왜 문제였나 (쉬운 말로)

**레시피를 만들 때 필요 없는 짐을 매번 들고 왔다.** 장바구니에 담긴 상품에서 알아야 하는 건 "재료명" 한 줄인데, 검색 엔진에서 상품 서류를 통째로 받아 오고 있었습니다. 그 서류에는 추천용으로 저장해 둔 숫자 1,536개 묶음이 붙어 있어서, 상품 하나가 21KB입니다. 장바구니에 10개가 담겨 있으면 210KB를 받아 재료명 10개만 쓰고 나머지는 버립니다. 검색 기능에서는 이미 같은 이유로 벡터를 빼고 받도록 고쳐 뒀는데, 레시피 쪽은 아무도 보지 않았습니다.

**추천 개수에 아무 제한이 없었다.** 검색은 페이지 번호와 개수를 검증해 이상한 값이면 400으로 끊도록 고쳤는데, 같은 성격의 추천 API `topK`는 무검증으로 남았습니다. 지금은 내부 상한 덕분에 서버 오류가 나지는 않지만, `topK=0`이나 음수를 넣으면 "추천할 게 없나 보다"처럼 보이는 빈 목록이 조용히 나가 원인을 알 수 없습니다.

**컨슈머 그룹 이름이 두 곳에 적혀 있었다.** 이벤트를 받는 그룹 이름을 설정 코드가 만들어 주는데, 리스너 쪽에도 같은 이름을 손으로 적어 두고 그 값이 설정을 덮어쓰고 있었습니다. 지금은 두 값이 같아서 문제가 없지만, 환경변수로 그룹 이름을 바꾸면 상품 쪽만 따라가고 장바구니·주문은 옛 이름에 남습니다.

**값이 빈 이벤트가 오면 그 자리에서 죽었다.** 앞선 라운드에서 역직렬화 방어를 정리하며 "이벤트가 통째로 비어 있는 경우"를 보던 한 줄을 지웠습니다. 지금 그런 이벤트를 보내는 곳은 없지만, 생기면 원인을 알 수 없는 오류로만 남습니다.

### 무엇을 바꿨나

- **레시피 경로도 벡터를 빼고 받는다** — 검색 경로와 같은 방식으로 맞췄다. 결과는 그대로다.
- **추천 개수에 1~50 상한을 뒀다** — 벗어나면 한글 안내와 함께 400으로 끊는다.
- **컨슈머 그룹 이름을 한 곳에서만 정한다** — 장바구니·주문 리스너의 중복 표기를 지웠다.
- **값이 빈 이벤트를 걸러내는 한 줄을 되살렸다.**
- **실패 로그 문구를 실제 감싸는 범위대로 고쳤다.**

### Before / After

| 항목 | Before | After |
|------|--------|-------|
| 레시피 보유 재료 조회 | `findAllById` — `_source` 전체(문서당 약 21KB) | `ids` 쿼리 + `_source`에서 `vector` 제외(약 371바이트) |
| 추천 `topK` | 무검증. 0·음수는 빈 목록, 큰 값은 내부 상한으로 흡수 | 1~50. 벗어나면 400 `RecommendErrorCode.INVALID_TOP_K` |
| `RecommendErrorCode` | 파일 없음(cart-recipe 라운드에서 상수 0개가 되어 삭제) | 상수 1개로 재생성 |
| 컨슈머 그룹 이름 | `ProductEventConsumer`만 어노테이션 값 삭제, cart·order는 중복 유지 | cart·order도 삭제 — 팩토리 한 곳에서만 정한다 |
| 상품 이벤트 null | `event.getData()`를 바로 호출 → 빈 레코드에서 `NullPointerException` 발생 | `event == null` 검사 복원 |
| 검색 부가 작업 실패 로그 | "검색 로그 저장 실패" — 프로필 갱신 요청도 함께 감싸는데 문구는 로그만 가리킴 | "검색 부가 작업 실패(로그 저장·프로필 갱신 요청)" |

### 변경 파일

**코드 (7개 · 신규 1)**

- `recommend/application/RecipeRecommendService.java` — `ProductSearchRepository` 주입을 `ElasticsearchOperations`로 교체, `_source` 필터
- `recommend/exception/RecommendErrorCode.java` — 신규(`INVALID_TOP_K`)
- `recommend/application/VectorRecommendPipeline.java` — `validateTopK` 추가
- `recommend/application/PersonalizedRecommendService.java`·`SimilarProductRecommendService.java` — 조회 전에 `validateTopK` 호출
- `recommend/presentation/RecommendationController.java` — `@Parameter` 설명에 허용 범위
- `event/consumer/CartEventConsumer.java`·`OrderEventConsumer.java` — `@KafkaListener`의 `groupId` 삭제
- `search/infrastructure/event/ProductEventConsumer.java` — `event == null` 복원
- `search/application/ProductSearchService.java` — 실패 로그 문구

**문서 (5개)**

- `specs/vector-similarity/*` — 에러 표 신설, `topK` 비즈니스 규칙·검증 시나리오·변경 이력
- `specs/taste-vector/*` — 개인화 추천 API의 `topK` 범위
- `specs/cart-recipe/*` — 보유 재료 조회 방식, 변경 이력
- `specs/keyword-search/*` — 컨슈머 그룹 이름의 출처
- `audits/open-items.md` — B-7(review 팩토리 방어 없음)·B-9(k8s 환경변수 3개로 확장)

### 검증

- `./gradlew :baro-ai:build` 통과 (컴파일 · spotless · checkstyle)
- `./gradlew :baro-ai:test`는 `NO-SOURCE`
- **기동·수동 확인은 못 했다** — 아래 항목이 [`open-items.md`](../open-items.md) A절에 더해진다

### 기동 확인이 필요하다 (사람이 직접 실행)

1. `GET /api/v1/recommendations/similar/{id}?topK=0` → 400 + `"추천 개수는 1 이상 50 이하여야 합니다."`, `topK=3` → 정상
2. 장바구니 상품이 있는 상태로 레시피 추천 1회 → `ownedIngredients`가 전과 같은지(벡터 제외가 재료명 조회에 영향이 없어야 한다)
3. 장바구니·주문 이벤트를 1건씩 발행 → `/actuator/beans` 또는 Kafka 컨슈머 그룹 목록에서 `ai-service-cart`·`ai-service-order`가 그대로인지

### 남긴 것 · 알려진 제약

- **review 컨슈머는 손대지 않았다** — `ReviewConsumer`의 중복 `groupId`, `reviewEventConsumerFactory`의 역직렬화 방어·에러 핸들러 부재. 팀원 소유라 [`open-items.md`](../open-items.md) B-7로 넘겼다
- **`topK` 상한 50은 근거가 얇다** — 화면에 그만큼 노출할 일이 없고 다양화 반복이 그만큼 늘어난다는 판단이지, 측정한 값이 아니다. 실제 사용 패턴이 보이면 조정한다
- **`RecommendErrorCode`를 다시 만들었다** — cart-recipe 라운드에서 "던지는 곳이 없어" 지운 파일이다. 이번에 실제로 던지는 분기가 생겨 복구했고, 추천 실패를 빈 목록으로 흘리는 정책은 그대로다

## 2026-09-08 모델 호출과 메시지 보호

**근거:** 사용자 요청으로 2026-09-08에 `baro-ai` 전체를 다시 감사한 결과다. 기존 감사(`00N-*.md`)처럼 작업 단위 하나를 좁게 본 것이 아니라 모듈 전체를 훑었고, 결과 문서는 [`full-module/`](../full-module/001-complexity-and-overengineering.md) 세 편이다. 여기서 "P0"는 동작하지 않거나 잘못된 설계로 판정해 반드시 고치기로 한 것, "P1"은 백엔드 설계 판단을 코드에 드러내기 위해 보강하기로 한 것을 가리킨다 — `core-scope.md`의 `priority: must/could` 라벨과는 다른 축이다. review 패키지는 팀원 소유라 이번 범위에서 제외했다.


### 왜 문제였나 (쉬운 말로)

**첫째, 레시피 추천 한 번이 서버의 일손 하나를 최대 90초까지 붙잡을 수 있었다.** 생성 모델(Gemini) 호출에 30초까지 기다리고 실패하면 세 번까지 다시 시도하도록 돼 있었는데, 그 기다림이 사용자 요청을 받는 일손 위에서 일어났다. 그 일손은 검색·자동완성과 함께 쓰는 공용 인력이라, 모델이 느려지면 레시피와 아무 상관 없는 검색까지 같이 멈출 수 있는 구조였다. 실제로 이 서비스에서 일어날 만한 장애 중 가장 현실적인 것이 이것인데 대비가 없었다.

**둘째, 처리하지 못한 메시지가 조용히 사라졌다.** 상품이 바뀌었다는 알림을 세 번 처리해 보고 안 되면 로그 한 줄만 남기고 버렸다. 그래서 어떤 상품이 검색에 안 뜨더라도 왜 안 뜨는지 되짚을 자료가 남지 않았다.

**셋째, 주소창의 사용자 번호만 바꾸면 남의 정보를 볼 수 있었다.** 개인화 추천과 레시피 추천이 주소에 적힌 번호를 그대로 믿었고, 레시피 쪽은 그 번호로 장바구니 서비스에 다시 물어보기까지 했다.

**넷째, 검색 엔진이 죽어도 "추천할 게 없음"과 똑같이 보였다.** 이 건은 같은 날 함께 고쳤지만 공유 인프라가 아니라 벡터 검색 고유 변경이라, 상세는 [`vector-similarity/refactor-log.md`](../../archive/vector-similarity/refactor-log.md) 2026-09-08에 있다. 여기서는 계약이 바뀐 사실만 아래 표에 남긴다.

### 무엇을 바꿨나

- **LLM 호출을 관문 하나로 모았다**(`common/llm/LlmGateway`). 사용자가 기다리는 호출은 3초에 끊고 다시 시도하지 않으며, 동시에 5건까지만 나간다. 색인처럼 사람이 안 기다리는 호출은 종전대로 30초·3회다. 응답 형식 강제와 호출 지표도 여기로 모았다.
- 재시도를 다 쓴 메시지는 원래 토픽 이름 뒤에 `.DLT`가 붙은 토픽으로 옮긴다. 몇 건이 그렇게 됐는지는 지표로 본다.
- 게이트웨이가 넣어 주는 `X-User-Id`가 오면 주소의 번호와 대조하고, 다르면 403으로 끊는다. **헤더가 없으면 막지 않는다** — 게이트웨이가 실제로 넣어 주는지 아직 확인되지 않았고(open-items B-2), 지금 필수로 만들면 두 API가 통째로 막힌다.

### Before / After

| 항목 | Before | After |
|---|---|---|
| 레시피 호출이 요청 스레드를 잡는 최대 시간 | 약 93초 (30초 × 3회 + 백오프) | 3초 |
| 모델이 멈췄을 때 묶이는 요청 스레드 | 제한 없음 (기본 200까지) | 5개 |
| 재시도 소진 메시지 | 폐기 (로그만) | `{토픽}.DLT`로 이동 + `kafka.records.dead_lettered` |
| 다른 사용자 ID로 조회 | 그대로 응답 | 헤더가 오면 403 `USER_MISMATCH` |
| Elasticsearch 조회 실패 시 추천 응답 | 200 + 빈 배열 | 503 `SEARCH_UNAVAILABLE` |
| LLM 호출 지표 | 없음 | `llm.call` (경로·결과 태그) |
| 추천 결과 지표 | 없음 | `recommendation.results`, `recommendation.results.reason` |

### API 계약 변경

5인 공용 저장소라 팀원이 나중에 놀라지 않게 남긴다.

| 엔드포인트 | 변경 |
|---|---|
| `GET /api/v1/recommendations/personalized/{userId}` | `X-User-Id` 헤더가 경로와 다르면 **403** (신규). 헤더 없으면 종전대로 |
| `GET /api/v1/recommendations/recipes/{userId}` | 위와 같음 |
| 추천·검색 전반 | Elasticsearch 조회 실패 시 **503** (신규). 그전에는 200 + 빈 결과 |

### 바꾼 파일

- 신규: `common/llm/LlmGateway.java`·`LlmCallKind.java`, `config/KafkaDeadLetterConfig.java`, `recommend/application/RecommendationMetrics.java`
- `config/LlmClientConfig.java` — 클라이언트를 요청/배치 두 개로 분리, 요청 경로 모델 직접 조립
- `config/KafkaConsumerConfig.java` — 공통 에러 핸들러에 실패 메시지를 별도 토픽으로 보내는 처리기 연결 (리뷰 팩토리는 손대지 않음)
- `recommend/infrastructure/llm/RecipeCandidateGenerator.java`·`search/infrastructure/llm/ProductIngredientNormalizer.java` — 관문 경유로 전환
- `recommend/presentation/RecommendationController.java` — 헤더 대조
- `recommend/exception/RecommendErrorCode.java` — `USER_MISMATCH` 추가
- 벡터 조회 실패 처리(`SearchErrorCode`·`VectorProductSearchService`)는 [`vector-similarity/refactor-log.md`](../../archive/vector-similarity/refactor-log.md) 2026-09-08 참고
- 테스트(신규): `LlmClientConfigTest`(2)·`LlmGatewayTest`(2)

### 검증

- `./gradlew :baro-ai:test` — **전건 통과**
- 요청 경로 채팅 클라이언트는 자동설정을 거치지 않고 직접 조립하므로, 배선이 실제로 되는지를 `LlmClientConfigTest`가 따로 확인한다 — 이 저장소에는 기동을 확인하는 테스트가 없어 빠뜨리면 배포 시점에야 드러난다
- **미검증:** 실패 메시지의 실제 발행(로컬 Kafka 필요), Gemini 실호출 지연이 3초 예산 안에 들어오는지, 게이트웨이가 `X-User-Id`를 넣는지

### 남긴 것

- 프롬프트 문구는 건드리지 않았다 — 골든셋으로 검증된 문장이라(69.0% → 90.5%) 고치면 같은 골든셋으로 다시 재야 한다. 관문은 외부 값의 중괄호만 지운다(치환 자리로 읽히는 것 방지)
- 리뷰 요약(`ReviewSummaryService`)은 관문을 쓰지 않는다 — 팀원 소유 코드라 이번 범위 밖. 응답 스키마 강제도 그쪽만 빠져 있다
- 요청 경로 상한 3초와 동시 5건은 실측이 아니라 게이트웨이 상한(5초)·기본 스레드 수(200)에서 끌어낸 값이다. 실호출 지연 분포를 재면 조정한다

## 2026-09-09 중복 설정과 이벤트 정리

**근거:** [`full-module/003-target-architecture-and-priority.md`](../full-module/003-target-architecture-and-priority.md)의 P2·P3 항목이다. P0·P1은 2026-09-08에 반영했고, 이번에 나머지를 처리했다. review 패키지 소유 항목(P2-3·P2-4·P3-5)은 팀원 몫이라 손대지 않았다.

### 왜 문제였나 (쉬운 말로)

작은 것들이지만 전부 "읽는 사람을 헷갈리게 하는" 종류였다.

**첫째, 아무 일도 하지 않는 설정이 남아 있었다.** "레시피 재료로 쓰지 않을 카테고리" 목록이 계속 비어 있어 아무것도 걸러내지 않았는데, 그 죽은 분기를 위해 설정 파일·설정 클래스·장바구니에서 받아 오는 필드가 함께 남아 있었다. 코드를 읽는 사람은 필터가 동작한다고 생각한다.

**둘째, 똑같이 생긴 응답 타입이 둘이었다.** 검색 결과용과 추천 결과용이 필드까지 같은데 따로 있었고, 레시피 추천은 한쪽을 다른 쪽으로 **필드마다 옮겨 담는 반복문**을 갖고 있었다. 두 타입이 다른 것을 나타내지 않는데 변환 코드만 존재했다.

**셋째, 이벤트 모델 다섯 중 하나만 모양이 달랐다.** 넷은 `record`인데 상품 이벤트만 옛 방식이었고, "역직렬화에 setter가 필요해서"라는 오해가 있었다 — 나머지 넷이 이미 record로 정상 소비되고 있어 근거가 없었다.

**넷째, 로그에 이모지가 섞여 있었다.** 취향 문제로 볼 수도 있지만, 운영 도구에서 검색·필터링할 때 걸리적거리고 포트폴리오로 코드를 보여 줄 때도 인상이 갈린다.

### 무엇을 바꿨나

| 항목 | Before | After |
|---|---|---|
| 제외 카테고리 필터 | 설정 클래스 + yml + 장바구니 카테고리 필드 + 판정 메서드 | 전부 삭제 (필요해지면 되살린다) |
| 상품 응답 타입 | `ProductSearchResponse` · `ProductRecommendResponse` (필드 동일) | `ProductSummaryResponse` 하나 |
| 상품 이벤트 모델 | Lombok `@Getter`/`@Setter` 클래스 | `record` (다른 이벤트 넷과 통일) |
| 로그 이모지 | ✅❌🔄📨⚠️ | 없음 |
| 미사용 Kafka producer 설정 | `application.yml`에 있으나 전용 팩토리가 있어 읽히지 않음 | 삭제 + 이유 주석 |

### API 계약 변경

응답 **본문은 그대로**이고 OpenAPI 스키마 이름만 바뀐다.

| 엔드포인트 | Before | After |
|---|---|---|
| 검색·추천·레시피의 상품 항목 | `ProductSearchResponse` / `ProductRecommendResponse` | `ProductSummaryResponse` |

### 바꾼 파일

- 삭제: `recommend/application/config/RecommendProperties.java`, `recommend/application/dto/ProductRecommendResponse.java`, `src/main/resources/recipe-recommend.yml`
- `search/application/dto/product/ProductSummaryResponse.java` — `ProductSearchResponse`에서 이름을 바꾸고 `from(ProductDocument)` 흡수
- `recommend/application/RecipeRecommendService.java` — 제외 필터·필드 복사 반복문 제거
- `recommend/infrastructure/client/dto/CartItemInfo.java` — 카테고리 코드 제거
- `search/infrastructure/event/ProductEvent.java` — record 전환
- 로그 이모지 제거 5파일

### 검증

- `./gradlew :baro-ai:build` — 전건 통과
- 상품 이벤트 record 전환은 **정적 확인까지만** 했다. 나머지 이벤트 넷이 이미 record로 소비되고 있다는 것이 근거이고, 실제 Kafka로 상품 이벤트를 흘려 보지는 않았다

### 하지 않은 것

- **`// [N단계: …]` 단계 주석과 Javadoc의 감사 문서 링크는 그대로 뒀다.** 감사에서 P3(건드리지 않아도 됨)으로 분류했던 항목인데, 확인해 보니 `java-comments.md`가 "baro-ai는 이 방식을 의도적으로 채택했다 — **되돌리지 않는다**"고 명시하고 있었다. 감사 항목이 프로젝트 규칙과 충돌했던 것이라 규칙을 따랐다
- **`SwaggerConfig`를 yml로 옮기지 못했다.** springdoc은 API 제목·설명을 프로퍼티로 받지 않아 `OpenAPI` 빈이 반드시 필요하다. 감사 항목(P3-4)이 틀렸다

## 2026-09-09 모델 재시도 차단과 지표 복구

[장바구니 추천 감사 010](../cart-recipe/010-unit-wide-audit.md)의 A-1과 B-1을 반영했다.

공유 인프라(`config/LlmClientConfig`·`common/llm/LlmGateway`)를 고친 변경이라 여기에도 남긴다. 계기·검증·쉬운 설명은 [`cart-recipe/refactor-log.md`](../cart-recipe/refactor-log.md) 2026-09-09(010) 절이 SSOT다.

| 무엇 | Before | After |
|------|--------|-------|
| `LlmClientConfig.buildClient` 재시도 옵션 | `attempts > 1`일 때만 명시 → 요청 경로는 SDK 기본(5회·백오프·타임아웃 취소도 재시도) | 두 경로 모두 명시. 1회일 때는 대기 0. `httpOptions(Duration, int)`로 분리 |
| 배치 경로 최악 산정(주석) | "30초 × 3회 + 백오프 = 93초", 상품당 180초 | 타임아웃이 재시도까지 감싸므로 약 36초. 값(30초·3회·poll 5건·15분)은 그대로 |
| `LlmGateway` 실패 결과 | 예외를 `invoke`에서 삼켜 전부 `empty` | `timed`가 `failed`로 기록 후 빈 결과. 결과 태그 4종(`success`·`empty`·`failed`·`rejected`) 전부 도달 가능 |

2026-09-08 절의 "요청 경로는 3초에 끊고 재시도하지 않는다"는 이 변경으로 비로소 사실이 됐다. 그전 상태의 근거(google-genai 1.37.0 `ApiClient.createHttpClient`·`RetryInterceptor` 바이트코드)는 `cart-recipe/010` A-1.


## 2026-09-22 시작 오류 두 건 수정

**계기:** 취향 벡터 가중 평균을 로컬에서 확인하려고 앱을 띄우다 드러났다([`taste-vector/refactor-log.md`](../../archive/taste-vector/refactor-log.md) 2026-09-22). 감사 문서 없이 버그 트랙으로 처리했고, 두 건 모두 매번 재현돼 사용자 결정으로 설정을 고쳤다.

### 왜 문제였나 (쉬운 말로)

**앱이 아예 뜨지 않았다.** k8s 설정(`k8s/apps/baro-ai/`)에도 빠진 값을 채우는 항목이 없어, 지금 코드로 만든 이미지는 배포 환경에서도 같은 이유로 뜨지 않는다(설정 파일로 확인, 배포해 보지는 않았다). 두 결함이 겹쳐 있었는데, 앞의 것이 먼저 앱을 멈춰서 뒤의 것은 앞의 것을 고친 뒤에야 보였다. baro-ai 테스트에는 앱 전체를 띄우는 테스트가 없어 테스트는 계속 통과하고 있었다.

1. **재색인용 상품 목록 클라이언트가 주소를 못 찾았다.** 이 클라이언트는 같은 서비스를 부르는 장바구니 클라이언트와 이름이 겹치지 않게 별도 식별자(`contextId`)를 받는다. 그런데 Feign은 주소·타임아웃 설정도 그 식별자 이름으로 찾는다. 설정에는 서비스 이름(`shopping-service`) 키만 있어서, 이 클라이언트는 주소가 없는 것으로 보고 서비스 목록 조회기(로드밸런서)를 찾다가 멈췄다. 코드 주석은 "두 클라이언트가 같은 설정을 공유한다"고 적고 있었는데 사실이 아니었다.
2. **baro-common의 행동 이력 발행기가 Kafka 발행 도구를 고르지 못했다.** 이 발행기는 장바구니·주문 모듈이 행동을 보낼 때 쓰는 것이라 baro-ai에는 필요 없다(baro-ai는 받는 쪽이다). 그런데 자동으로 켜지고, 발행 도구(`KafkaTemplate`)가 딱 하나 있다고 가정한다. 2026-09-08에 실패 메시지 보존용 도구가 2개 추가되면서 3개가 됐고, 어느 것을 쓸지 정하지 못해 기동이 멈췄다. 감사 [`002`](002-dependencies-config-and-dead-code.md) C-3이 "지금은 빈 2개가 노는 것 외 비용이 없다"며 미뤄 둔 항목이 이 변경으로 기동 실패가 된 것이다.

### 무엇을 바꿨나

| 무엇 | Before | After |
|------|--------|-------|
| `spring.cloud.openfeign.client.config` | `shopping-service` 키 하나 | `productCatalogClient` 키를 같은 값(주소·연결 1초·읽기 3초)으로 추가 |
| `ProductCatalogClient` 주석 | "타임아웃은 두 클라이언트가 같은 설정을 공유" | 설정을 `contextId`로 찾으므로 키를 따로 둔다 |
| `history.log.enabled` | 없음 → 기본값 `true`로 발행기·AOP 빈 생성 | `false` — baro-ai에서 발행기를 만들지 않는다. baro-common 코드는 건드리지 않았다 |

### 바꾼 파일

- `src/main/resources/application.yml`
- `search/infrastructure/client/ProductCatalogClient.java` — 주석만

### 검증

- **재현:** 변경 전 코드로 `bootRun`하면 첫 번째는 `IllegalStateException: No Feign Client for loadBalancing defined`, 첫 번째를 고친 뒤에는 `No qualifying bean of type 'KafkaTemplate<?, ?>' available: expected single matching bean but found 3`로 멈췄다. 원인은 spring-cloud-openfeign 4.3.0 `FeignClientFactoryBean.isUrlAvailableInConfig(contextId)`로 확인했다
- **수정 후:** 같은 명령으로 기동되고 컨슈머 4개가 파티션을 받았다. 이 상태에서 취향 벡터 로컬 확인(시나리오 9개)을 돌렸다
- `./gradlew :baro-ai:test` 98건 통과, `./gradlew :baro-ai:build -x test`(정적 검사) 통과

### 남긴 것

- **앱 전체를 띄우는 테스트가 없다.** 이번 두 결함은 "기동만 해 봐도" 잡히는 종류였다. 기동 확인 테스트를 둘지는 사용자 결정이다(테스트 도입은 코드 변경이 끝난 뒤로 미룬 상태)
- **재색인 API 실동작은 여전히 미검증이다.** 주소를 찾게 됐을 뿐, `baro-shopping`을 띄워 실제로 불러 보지는 않았다

## 2026-12-10 레시피 추천과 상품 검색 정리

유사 상품·개인화 추천을 종료하고 레시피·검색·재료별로 패키지를 옮겼다. 변경 전후의 요청과 응답, 상품 벡터와 Kafka 재처리 헤더 호환성, 재료 별칭 작업과 합칠 지점은 [구현 스펙의 검증 결과](../../specs/cross-cutting/recipe-search-focus.md)에 기록했다.

## 2026-12-11 공통 설정과 모델 호출 정리

SwaggerConfig를 config에 모으고, LlmGateway에서 쓰이지 않는 asData와 temperature 인자를 제거했다. 기존 프롬프트와 모델 정책을 유지했다. 과거 검색·추천과 종료한 개인화·유사 상품 실험 파일 26개를 [실험 보관함](../../archive/README.md)으로 옮겼다. [감사 004과 검증 결과](004-structure.md)

## 2026-12-11 로컬 도구 정리

원본 적재와 검색·추천 평가, 로컬 실행 도구를 분리했다. [감사 005와 검증 결과](005-local-tools.md) · [도구별 시작 파일](../../../scripts/README.md)

## 2026-12-23 2차 병렬 리팩터링

관리자 검토에서 상품, 재료표, 조리 단계별로 근거를 확인하는 코드를 분리했다. 자동완성은 요청한 후보 개수를 먼저 확인하고 짧은 검색어는 조회 없이 반환한다. 성과표는 집계와 출력을 분리했다. 공통 모델 호출에는 동시 요청 한도와 실패 후 다음 요청을 받는지 확인하는 테스트를 추가했다.

편집 전 빌드에서는 Java 테스트 257개가 통과했다. 별도 실행에서 `SingleTurnPurchaseIntegrationTest`가 Elasticsearch 연결 시간 초과로 초기화에 실패했다. 제한 시간을 변경하지 않고 편집 후 전체 테스트를 다시 실행해 266개가 통과했다. 빌드와 Python 테스트 106개도 통과했고 같은 자료로 만든 성과표는 편집 전과 일치했다.

독립 검토자가 변경 전후 소스를 비교했다. 관리자 중복 접수 테스트는 저장소가 충돌을 반환했을 때의 응답을 확인한다. 실제 동시 쓰기는 검증하지 않았다.

## 2026-12-23 3차 병렬 리팩터링

재료의 가공 형태는 매대에서 먼저 확인하고, 매대에 해당 규칙이 없을 때만 상품명을 확인하도록 기존 판정 순서를 코드에 드러냈다. 상품 검색에서는 페이지 범위 계산과 재료별 구매 가능 상품 선별을 분리했다. 추천 요청과 배치 요청이 각각 어떤 모델 클라이언트를 쓰는지 호출부에서 확인할 수 있게 했다. 평가 도구에서는 원본 파일 검산과 개발용 표본이 최종 평가에 섞였는지 확인하는 코드를 정리했다.

독립 검토자가 편집 전후 파일을 비교했다. Java 테스트 277개와 Python 테스트 109개가 통과했다. 빌드와 저장된 성과표 검산도 통과했다. 실제 유료 모델 호출은 하지 않았다. 아래 검색 실패 처리와 별도 검토 항목은 그대로 남겨 뒀다.

## 2026-12-23 4차 병렬 리팩터링

재료 사전 형식에 따라 상품명을 확인하는 조건과 과거 승인 근거를 확인하는 조건을 나눴다. 구매 후보 검색에서는 상품을 고르는 필수 조건과 순위에만 영향을 주는 상품명 일치 조건을 분리했다. 모델 응답 변환과 사용량 기록도 분리했다. 평가용 장바구니에서는 상품 정보 대조와 재고 선택 과정을 나눴다.

독립 검토자가 편집 전후 파일을 비교했다. Java 테스트 289개와 Python 테스트 112개가 통과했다. 빌드와 저장된 성과표 검산도 통과했다. 모델 응답과 평가용 장바구니는 모의 응답으로 확인했다. 검색 실패 처리와 아래 별도 검토 항목은 변경하지 않았다.

## 2026-12-23 5차 병렬 리팩터링

상품명과 레시피 문구를 근거로 두 이름이 같은 재료인지 판단하는 조건을 분리했다. 상품 검색에서는 첫 페이지에 조리 용도가 맞는 상품이 없을 때 다음 페이지를 조회하는 조건을 명확히 했다. 추천 요청이 동시 호출 한도에 도달해도 상품 재료 판정은 계속할 수 있는지 확인했다. 평가 도구에서는 상품별 점수를 집계하는 과정과 두 실행의 비용을 비교하는 과정을 정리했다.

이전 작업의 주석도 재검토했다. ‘여러 형태’처럼 대상이 불분명한 말은 실제 재료명과 판정 규칙으로 바꿨다. 별도 검토자 두 명이 동작과 설명을 나눠 확인했다. 검토에서 지적한 재료명 비교 대상과 모델에 전달하는 상품 정보 설명을 고치고 다시 확인받았다.

빌드와 Java 테스트 292개, Python 테스트 114개가 통과했다. 편집 전후 비용 비교 입력 256가지와 상품 채점 조합 27가지의 결과가 일치했다. 유료 모델을 호출하거나 운영 데이터를 변경하지 않았다.

## 2026-12-23 6차 병렬 리팩터링

재료 사전을 갱신할 때 이미 비교한 문구는 저장된 모델 판정을 사용하고 누락된 문구만 다시 묻는 과정을 분리했다. 이전 형식의 사전에서 상품별로 재료를 확인하는 이유는 계란과 달걀 예시로 설명했다. 상품 검색은 두 검색 결과의 순위를 합산하는 과정과 요청한 페이지를 자르는 과정을 나눴다. 모델 호출 실패 로그에서는 응답 원문을 제외하고 상태 코드와 시간 초과를 구분하는지 확인했다.

[장바구니 평가 안내](../../../scripts/evaluation/cart_recipe/README.md)에 목적별 시작점을 추가했다. 테스트와 패키지 초기화 파일을 제외한 Python 모듈 55개 중 통합 평가와 성과표 검산에서 25개를 참조한다. 테스트에서 추가로 20개를 참조하며 나머지 10개는 당시 실험을 재현하거나 결과를 검토하는 명령에 사용한다. 파일은 삭제하거나 옮기지 않았다.

독립 검토자가 코드 변경과 스크립트 의존 관계를 각각 확인했다. Java 테스트 296개, Python 테스트 114개 및 저장된 성과표 검산이 통과했다. 실제 모델 호출과 과거 유료 실험은 실행하지 않았다.

## 2026-12-23 7차 병렬 리팩터링

재료 사전에서 다시 확인할 이름을 찾는 과정과 두 별칭 묶음을 합칠 수 있는지 판단하는 과정을 분리했다. 철회한 두 이름이 다른 별칭을 거쳐 다시 합쳐지지 않는지 확인했다. 검색어를 숫자 목록으로 변환하는 요청에서는 응답을 읽는 과정과 검색에 사용할 수 있는 값인지 확인하는 과정을 나눴다.

관리자 요청이 실패할 때 HTTP 상태와 응답 본문에 같은 상태 코드가 들어가는지 검증했다. 유료 평가 승인에 파일 내용이 포함되는 `paid.py`는 그대로 두고, 임시 기록으로 호출 한도와 비용 누락 처리 방식을 확인했다.

독립 검토자가 변경 전후 파일을 대조했다. `dev.sh test`에서 Java 테스트 305개가 통과했고 `dev.sh build`도 통과했다. 장바구니 평가의 Python 테스트 117개와 저장한 성과표 검산이 통과했다. 임베딩 요청은 로컬 모의 서버에서 검증했고 실제 유료 호출은 하지 않았다.

## 2026-12-23 8차 병렬 리팩터링

재료 사전을 처음 만드는 과정과 변경된 상품이나 레시피만 반영하는 과정을 분리했다. 관리자가 결정을 제출할 때와 대기열에서 꺼내 적용할 때 각각 검토한 버전이 여전히 유효한지 확인한다. 구매할 상품은 처음에 재료별로 두 개까지 찾는다. 두 개가 모두 나왔는데 하나라도 재료나 조리 용도가 맞지 않으면 그 재료만 다시 검색한다.

공통 모델 호출과 HTTP 예외 처리의 사용처를 확인하고 기존 패키지와 접근 범위를 유지했다. 평가 도구에서는 `evaluate_baskets.py`가 사용하지 않는 `datetime`, `timezone`, `Counter`만 제거했다. Java 평가 도구는 스크립트에서 직접 실행하거나 과거 결과를 검산할 때 사용한다.

독립 검토자가 변경 전후 파일을 대조했다. `dev.sh test`에서 Java 테스트 307개가 통과했고 `dev.sh build`도 통과했다. 장바구니 추천 평가 테스트 117개와 `test_evaluate_baskets` 7개, 저장된 성과표 검산이 통과했다. 실제 유료 모델은 호출하지 않았다.

## 2026-12-23 9차 병렬 리팩터링

재료 사전 갱신과 알림 대기를 분리했다. 갱신에 실패하면 새 알림이 없어도 다시 시도한다. 색인이 교체되면 기존 사전에만 남은 문서도 확인한다. 같은 색인에서는 샤드마다 마지막으로 처리한 변경 번호 다음부터 최대 128개 번호를 조회한다.

상품 문서를 먼저 저장한 뒤 모델이 추출한 재료명을 검증한다. 답변에 상품 순번이 중복되면 해당 요청의 답변을 모두 버린다. 순번이 모두 맞아도 모델이 인용한 문구가 판매명에 없으면 그 상품의 답변만 제외한다.

독립 검토자가 수정 전후 파일을 대조했다. 관리자 요청으로도 사전 갱신을 시작할 수 있다는 점과 알림을 하나만 남기는 이유를 주석에 반영했다. Java 테스트는 307개에서 315개로 늘었고 모두 통과했다. 빌드와 Python 테스트 124개도 통과했다.

저장된 평가 100건에서 미판정은 없었다. 기존 응답과 판정 기록으로 임시 폴더에서 다시 계산한 6단계 결과와 보고서, 통합 평가 결과가 원본과 일치했다. 변경한 서버로 추천을 다시 요청하거나 유료 모델을 호출하지 않았다.

## 2026-12-23 10차 병렬 리팩터링

재료 사전에 모델 판정을 저장하는 과정과 새 사전 버전을 게시하는 조건을 분리했다. 공공 레시피는 재료표와 조리 단계에서 인용한 문구를 각각 검사한다. 새 색인에 저장된 레시피 수가 입력 건수와 일치해야 검색 대상을 바꾼다.

상품 이벤트는 삭제를 처리하기 전에 앞서 받은 생성·수정 요청부터 저장한다. 일괄 저장이 실패하면 그 묶음의 첫 이벤트 위치를 보고한다. 상품에만 쓰던 Kafka 수신 설정을 한 메서드로 모았다. 실패 메시지 발행 지표는 전송을 시도하기 전에 증가한다는 점을 명시했다.

독립 검토 후 같은 레시피를 다시 게시하는 경우까지 고려해 클래스 설명을 고쳤다. 상품 삭제 실패 테스트는 삭제 뒤의 상품이 저장되지 않는지도 확인한다. 두 변경 모두 재검토를 마쳤다.

Java 테스트는 315개에서 324개로 늘었고 모두 통과했다. 빌드와 Python 테스트 124개, 저장된 평가 자료 검산도 통과했다. 실제 Kafka에서 실패 후 어느 메시지부터 다시 읽는지는 아래 P3에서 별도로 확인한다.

## 2026-12-23 11차 조회와 설정

게시된 사전의 버전을 확인하는 과정과 상품별 근거를 읽는 과정을 나눴다. 구형 사전에서만 상품별 근거를 추가로 읽는다. 상품 재색인에서는 쇼핑 서비스의 수정 시각을 변환하는 조건과 로컬 등록 스크립트가 넣은 행 번호를 상품 설명에서 제외하는 조건을 분리했다.

## 2026-12-23 12차 호환성과 중복 정리

판매명이 같으면 도매 자료의 출처를 이어받는다. 기존 재료 판정을 다시 쓰려면 분류 코드와 분류명, 추출 규칙 버전도 같아야 한다. 기존 상품 문서의 타입 이름과 구형 사전 조회는 유지했다. API 문서 설정의 중복 메서드를 없애고 설정 설명을 바로잡았다. 설정 키와 값은 바뀌지 않았다.

## 2026-12-23 13차 구조와 테스트 검수

구조, 테스트, 문서를 나눠 독립 검토했다. 재료 사전과 추천·검색이 서로 참조하는 문서와 서비스는 기존 위치에 뒀다. 다섯 영역의 Java 파일 78개에서 명시적 import 관계가 바뀌지 않았다.

낮은 버전의 사전은 무시하고 새 사전에 없는 별칭은 제거하는지 검증했다. 사전 조회가 404일 때 처음부터 사전이 없었던 경우와 이미 읽은 사전이 있는 경우를 구분했다. 단일 추천 요청의 입력과 장바구니 조회, 구매 후보 검색, 상품 이벤트 처리 설명도 실제 코드에 맞췄다.

## 2026-12-23 14차 최종 교차 검증

구현에 참여하지 않은 검토자가 동작과 계약, 코드와 주석, 문서를 각각 확인했다. 상품 분류명과 매대 코드를 구분하고 재색인에 실제로 전달한 상품 목록까지 검사하도록 보완한 뒤 다시 검토받았다.

11차 직전과 비교해 최상위 클래스 102개의 공개 선언이 일치했다. 모델 지시문과 출력 스키마, 이벤트 형식과 상품 문서 매핑은 유지했다. Java 테스트는 324개에서 333개로 늘었고 실패와 건너뛴 테스트 없이 통과했다. 빌드, 코드 스타일 검사, Python 평가 테스트 124개와 데이터 준비 테스트 36개도 통과했다.

저장된 평가 100건에는 미판정이 없었다. 기존 답변과 판정으로 다시 계산한 6단계 결과와 보고서, 통합 평가 결과가 원본과 일치했다. 실제 모델 호출, 기존 데이터 재색인, Kafka 장애 재현은 진행하지 않았다.

## 전체 리팩터링 이후 재설계 검토

[모듈 전체 재설계 감사 008](../full-module/008-redesign-review.md)에서 아래 8개 항목을 다시 확인하고 추가 후보와 모의 재현 결과를 정리했다.

리팩터링에서는 실패 처리 방식과 비용 집계 기준을 유지하고 삭제 후보도 남겨 뒀다.

### 3-2. 검색 및 실패 처리 흐름

상품명으로 검색할 때 하이브리드 검색이 켜져 있으면 `ProductSearchService`가 `HybridSearchService`에 검색을 맡긴다. 이 서비스는 색인에 쓴 모델을 확인하고 검색어를 벡터로 바꾼다. 벡터 검색과 키워드 검색에서 얻은 순위를 합산한 뒤 요청한 페이지를 반환한다.

모델이 맞지 않거나 벡터 검색 준비와 조회 중에 입출력 오류, 데이터 접근 오류 또는 스레드 중단이 발생하면 실패 사유를 기록하고 호출자가 키워드 검색을 수행한다. 스레드가 중단된 경우에는 중단 표시를 복원한다. 키워드 후보 조회에서 발생한 예외는 호출자에게 전파된다.

재설계할 때는 어느 단계에서 키워드 검색으로 전환하고 어느 오류를 호출자에게 전달하는지 한 곳에서 읽을 수 있게 할 방법을 검토한다. 실패 유형별 검색 횟수와 지표, 동점 상품 순서와 페이지 경계를 먼저 테스트로 확인한다.

### 9. 별도 검토 대상으로 관리할 사항

| 항목 | 전체 리팩터링 후 확인할 질문 |
|---|---|
| P1 실패 메시지 발행 지표 | `KafkaDeadLetterConfig`는 발행 전에 `kafka.records.dead_lettered`를 증가시킨다. 발행 시도와 성공을 어떻게 구분할까? |
| P2 실패 메시지 발행 오류 | 같은 설정에서 발행 예외를 기록하고 처리를 끝낸다. 전송에 실패한 메시지를 다시 처리할 수 있는지 확인한 뒤 복구 방식을 정한다. |
| P3 상품 이벤트 일괄 처리 | `KafkaConsumerConfig`와 `ProductEventConsumer`를 함께 검증한다. 묶음 중간의 메시지를 객체로 변환하지 못하면 어디까지 처리 완료로 기록하고 어느 메시지부터 다시 읽는가? |
| P4 재료 추출 코드 | `IngredientExtractionService`와 `IngredientExtraction`의 빈 등록과 테스트, 실행 스크립트, 보관 실험을 확인한 뒤 삭제 여부를 판단한다. `normalize_ingredients.py`가 사용하는 `IngredientPrompts.main()`은 유지한다. |
| P5 구매 후보 검색 | `evaluate_baskets.py`가 실행하는 `PurchaseCardProbe`는 문자열 하나를 받는 `ProductQueryFactory.purchaseCandidates`를 호출한다. 평가에 쓰는 자바 실행 파일과 함께 확인한 뒤 유지 여부를 정한다. |
| P6 평가 비용 집계 | `cart_recipe/run.py`가 단계별 첫 로그를 사용한다. 같은 단계에서 모델을 두 번 호출했을 때 각 호출의 사용량을 구분할 수 있는지 `EvaluationApp`의 로그와 대조한다. |
| P7 공용 모델 설정 | `LlmClientConfig`의 기본 배치 클라이언트는 `chatClient`라는 이름으로도 등록된다. 설정을 분리하기 전에 리뷰 담당자와 `ReviewSummaryService`의 주입 대상과 호출 정책을 확인한다. |
