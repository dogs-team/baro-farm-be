# 바로팜 AI 모듈 감사 007 — 중복 로직과 문서 연결 (2026-12-11)

단건 등록과 일괄 적재에 같은 재료표와 모델 응답을 주면 서로 다른 재료가 검색 대상으로 남는 사례를 재현했다. 동작을 유지하며 정리할 Java 코드 네 곳도 찾았다. 파일 전체를 안전하게 삭제할 근거는 찾지 못했다.

## 범위와 확인 방법

저장소의 `main` 커밋 `4a178825`와 감사 시작 시점의 미커밋 변경을 함께 봤다. 하이브리드 검색과 추천 흐름 변경이 포함된다. [감사 체크리스트](../../templates/audit-checklist.md)와 [모듈 전체 감사 양식](../../templates/README.md)을 적용했다. 독립 검토자가 Java 호출부를 대조했다. 리뷰 기능은 공용 설정과 등록 경로만 확인했다.

| 확인 대상 | 확인한 범위 |
|---|---|
| 사용자 요청과 추천 품질 | 단건 등록과 대량 게시에서 재료표 인용이 검색 키로 바뀌는 지점을 비교했다. 저장된 키는 [원문 검색](../../../src/main/java/com/barofarm/ai/recipe/repository/RecipeRepository.java)의 후보 점수와 필수·제외 조건에 쓰인다. |
| 외부 호출과 성능 | 모델 응답을 고정했다. 모델 호출·실제 검색 요청·지연 측정은 하지 않았다. 중복 제거로 호출 수나 응답 시간이 줄어든다고 판단하지 않았다. |
| 이벤트와 색인 | 상품 저장, 재료명 보강, 변경 기록과 삭제 순서를 코드로 추적했다. 실제 이벤트 발행이나 색인 갱신은 하지 않았다. |
| 변경 범위 | Java 주 코드 103개와 테스트·평가 도구의 호출, Python 25개의 함수 참조, 리소스 로딩, 문서 경로와 주요 계약을 대조했다. 개인 자료와 빌드 산출물은 삭제 판정에서 제외했다. |

## P0 · 재료표 인용 검증에서 재현한 차이

단건 등록의 [Java 검증기](../../../src/main/java/com/barofarm/ai/ingredient/service/IngredientExtractionService.java)는 인용이 나온 한 위치에서 단어 끝과 가공 형태를 모두 검사한다. 일괄 적재의 [Python 검증기](../../../scripts/data_setup/normalize_ingredients.py)는 두 조건을 각각 재료표 전체에서 검사한다. 첫 번째 ‘감자’가 형태 검사를, 두 번째 ‘감자’가 단어 끝 검사를 통과하면 두 조건을 모두 만족한 것처럼 처리한다.

모델이 재료표에서 `감자`와 `소금`을 각각 같은 이름과 인용으로 반환하고 단계 근거는 비워 둔 상황을 가정했다. 아래는 기존 로컬 빌드의 Java `verifyIngredients`와 Python `enrich_recipe`에 넣어 얻은 값이다. Python 출력은 네 경우 모두 Java [전체 게시 검증](../../../src/main/java/com/barofarm/ai/ingredient/service/RecipePublishService.java)의 `validate`를 통과했다.

| 재료표 | 단건 등록 | 일괄 적재 |
|---|---|---|
| 감자탕, 감자 전분, 소금 | 소금 | **감자**, 소금 |
| 감자 전분, 소금 | 소금 | 소금 |
| 감자, 소금 | 감자, 소금 | 감자, 소금 |
| 감자 전분, 감자, 소금 | 감자, 소금 | 감자, 소금 |

첫 입력은 생감자를 별도로 명시하지 않았는데도 감자 검색 후보에 들 수 있다. 이 차이는 합성 입력에서 확인했다. 현재 게시된 원문에서 발생하는 빈도는 확인하지 않았다.

**수정 제안**은 두 경로가 같은 예시를 테스트하도록 만들고 Python이 한 위치에서 두 조건을 확인하도록 바꾸는 것이다. ‘감자 전분, 감자, 소금’처럼 정상 인용도 있는 경우에는 감자가 남아야 한다. [단건 등록 계약](../../decisions/005-cart-recipe-selection.md#영향)에 맞춰 검증하고 같은 단계의 인용 충돌 처리도 대조한다. 검색 대상이 달라질 수 있으므로 별도 버그 수정으로 다룬다. 기존 원문 재처리 여부는 영향 건수를 확인한 뒤 판단한다.

## P1 · 동작을 유지할 수 있는 정리 후보

| 대상 | 발견한 문제와 제안 | 그대로 지킬 동작과 확인 방법 |
|---|---|---|
| [장바구니 항목](../../../src/main/java/com/barofarm/ai/recipe/dto/CartItemInfo.java) 16~21행 | 상품명이 로그 식별용으로 남아 있으나 [장바구니 클라이언트](../../../src/main/java/com/barofarm/ai/recipe/client/CartClient.java)는 ID만 꺼낸다. 추천은 상품 색인에서 판매명을 읽는다. AI 내부 수신 필드와 테스트 생성자를 정리할 수 있다. | 쇼핑 응답은 그대로 두고 추가 필드가 있는 원본 JSON을 읽어 같은 ID를 얻는지 검사한다. |
| [추천 서비스](../../../src/main/java/com/barofarm/ai/recipe/service/RecipeRecommendService.java) 183·203·284행 | 사전 버전이 0이면 원문 검색·선택·구매 조회에 사전을 생략한다. 세 메서드 모두 빈 사전을 다시 넘긴다. 요청에서 읽은 사전을 그대로 넘기면 세 분기가 줄어든다. | 사전 버전이 실제 판정을 바꾸는 159·196행은 유지한다. 사전 사용 전후 각각 원문 ID·모델 입력·구매 카드를 비교한다. |
| [상품 색인](../../../src/main/java/com/barofarm/ai/search/service/ProductIndexService.java) 37~50·93~104·116~119행 | 조회와 변경 기록에서 같은 상품 ID 목록을 두 번 만든다. 필수 주입인 [변경 기록 객체](../../../src/main/java/com/barofarm/ai/ingredient/service/ProductAliasChanges.java)를 직접 생성하는 테스트에서 생략해 별도 경로가 생긴다. ID 목록을 재사용하고 생성자에서 의존성을 받는다. | 원본 이벤트 순서는 유지한다. 같은 ID의 마지막 값, 저장 후 변경 기록, 삭제 전 표시, 대기열이 없는 경우를 검사한다. |
| [모델 설정](../../../src/main/java/com/barofarm/ai/config/LlmClientConfig.java) 34·106행과 [사전 판정](../../../src/main/java/com/barofarm/ai/ingredient/service/IngredientAiService.java) 122·226행 | 배치 호출 모델 이름과 판정 캐시 두 곳에 같은 문자열이 있다. 모델을 교체할 때 이전 판정을 잘못 재사용할 수 있다. 실제 배치 모델 이름을 공유한다. | 현재 입력의 캐시 키가 동일하고 모델명을 변경한 경우에만 해당 값의 차이가 반영되는지 비교한다. 원문 선택 실험과 리뷰 설정은 유지한다. |

## P1 · 다음 작업을 잘못 안내할 수 있는 문서

| 위치 | 확인한 차이와 정리 방향 |
|---|---|
| [저장소 README](../../../../README.md) 85~104행과 [상품 분류](../../product/catalog-categories.md) 13행 | [종료된 유사 상품·개인화 추천](../../specs/cross-cutting/recipe-search-focus.md)을 현재 기능으로 설명한다. 루트에서 [AI 문서 첫 화면](../../README.md)으로 연결하고 현재 원문 추천과 검색을 안내한다. 루트 문서는 모듈 밖이다. |
| [제품 범위](../../product/mvp.md) 17행 | 판매 대상 21,261개로 적혀 있다. [분류 CSV](../../../data/recommendations/product-shopping-categories.csv)의 대분류를 집계하면 판매 21,257행과 판매 제외 413행이다. 수치는 분류 문서 한 곳에서 관리하고 로컬 선택 기능인 하이브리드 검색을 구분한다. 과거 측정값은 보존한다. |
| [미결 항목](../open-items.md) 94행 | B-13이 카테고리 4행 추가를 실행 대기로 표시한다. [원래 실험](../../specs/cart-recipe/pantry-staples-and-catalog-coverage.md)은 9월 기준이다. 과거 항목으로 표시하고 현재의 대분류 10개·매대 54개를 유지한다. |
| [인덱스 매핑](../../ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md)과 [용어집](../../product/glossary.md) | [사전 저장소](../../../src/main/java/com/barofarm/ai/ingredient/repository/IngredientAliasRepository.java)가 읽고 쓰는 `ingredient-alias`와 `ingredient-alias-pending`이 목록에 없다. 상태 필터의 `buildBoolQuery` 참조는 [현재 질의 조립 코드](../../../src/main/java/com/barofarm/ai/search/repository/ProductQueryFactory.java)의 `applyStatusFilter`와 `autocomplete`로 바꿀 수 있다. |
| [검색 스펙](../../specs/keyword-search/product-search-and-autocomplete.md) 38·75·88행 | 재료명 필드는 `normalizedIngredientName`이다. [상품 이벤트](../../../src/main/java/com/barofarm/ai/search/dto/ProductEvent.java)의 경로·매대·배정 여부가 표에서 빠졌다. 실패 토픽 전송은 [발행 실패 처리](../../../src/main/java/com/barofarm/ai/config/KafkaDeadLetterConfig.java)를 반영해 성공 조건을 명시한다. |
| [스펙 목록](../../specs/README.md) 17행과 [호출 환경](../../product/platform.md) | 모든 요청이 게이트웨이를 거친다는 문장과 로컬 직접 호출 설명이 섞여 있다. 로컬 확인 경로와 배포 환경의 가정을 분리한다. 배포 환경은 이번에 확인하지 않았다. |

## P2 · README와 하네스에서 문서 찾기

감사 문서를 추가하기 전의 수치다. Markdown 본문의 상대 링크를 따라가며 코드 블록과 외부 URL을 제외했다. 폴더 링크는 그 안의 README로 연결했다. 개인 포트폴리오와 로컬 설정은 Git 추적 문서 수에서 제외했다.

| 진입점 | 확인 결과 |
|---|---|
| 루트 README | AI 문서로 가는 상대 링크가 없다. `baro-ai/README.md`도 없다. 현재 첫 화면은 [docs/README.md](../../README.md)다. |
| AI 문서 첫 화면 | Git에서 추적하는 Markdown 102개 중 현재 작업본의 링크로 98개에 도달했다. 커밋만 기준으로 보면 96개다. 미커밋 추천 흐름 변경이 두 문서를 추가로 연결한다. |
| Codex | 루트와 모듈의 `AGENTS.md`에서 기능·스펙·양식·하네스 안내까지 연결된다. `.codex/config.toml`은 플러그인을 활성화한다. 실제 훅 실행은 검사하지 않았다. |
| 공용 설정과 Claude | `.claude/harness.conf`의 문서 경로 10개가 모두 존재한다. 이 파일은 Codex도 사용한다. 별도 `CLAUDE.md`나 프로젝트의 Claude 설정 파일은 발견하지 못했다. Claude가 자동으로 읽는지는 확인할 수 없다. |
| 새로 복제한 저장소 | [Git 제외 규칙](../../../../.gitignore)에 두 AGENTS 파일, 하네스 설정과 안내가 들어 있다. 공유 README에서는 Git에 포함된 문서만 연결한다. 하이브리드 스펙과 평가 도구 등은 현재 미추적이므로 문서 변경을 공유할 때 함께 확인한다. |

현재 작업본에서 빠진 네 문서는 [제품 문서 목록](../../product/README.md), [옥수수 사례](../cart-recipe/012-corn-and-purchase-cards.md), [전자상거래 추천 사례](../../reports/ecommerce-recommendation-cases.md), [레시피 추천 평가](<../../reports/바로팜 레시피 추천 평가.md>)다. 제품 목록과 평가 안내는 첫 화면에, 사례는 해당 감사나 보고서 목록에 연결하는 편이 좋다.

추적 문서의 깨진 상대 링크 한 건은 [모델 평가 011](../cart-recipe/011-openai-model-evaluation.md) 19행의 ‘과거 결과’다. [감사 목록](../README.md)에 같은 보고서의 과거 커밋 링크가 있다. 개인 포트폴리오에는 이동 전 경로가 별도로 남아 있다.

하네스 설정의 `CONTRACT_PATHS`에는 사라진 `IngredientCatalogAdmin.java`가 남았다. 실제 컨트롤러는 기존 패턴에 포함된다. [감사 양식](../../templates/how-to-doc.md) 70행은 체크리스트 16개를 가정하지만 현재 표에는 여섯 관점이 있다. 특정 번호 대신 체크리스트를 연결하면 양식이 다시 어긋날 가능성이 줄어든다.

## P3 · 유지하거나 판단을 보류할 항목

- [구매 후보 질의](../../../src/main/java/com/barofarm/ai/search/repository/ProductQueryFactory.java)의 문자열 입력 메서드는 [평가 도구](../../../scripts/evaluation/PurchaseCardProbe.java)에서 쓴다. 조건부 하이브리드 검색과 Spring 자동 등록 객체도 직접 호출 수만으로 삭제하지 않는다.
- [추천 사유](../../../src/main/java/com/barofarm/ai/recipe/dto/RecipeRecommendReason.java)의 `INGREDIENTS_NOT_INDEXED`는 현재 Java 반환 경로가 없다. 공개 응답 규격에서의 제거 여부와 [과거 평가 해석](../../../scripts/evaluation/evaluate_baskets.py)은 별개로 검토한다.
- 과거 골든셋의 [지표 계산](https://github.com/dogs-team/baro-farm-be/blob/d6ac4a37f72e08a3fa3f00865ad1f261ab9dce05/baro-ai/scripts/evaluation/goldenset/analyse_arms.py)과 [채점표 생성](https://github.com/dogs-team/baro-farm-be/blob/d6ac4a37f72e08a3fa3f00865ad1f261ab9dce05/baro-ai/scripts/evaluation/goldenset/compare_arms_sheet.py)에 정규화와 파일 읽기가 겹친다. 당시 결과 재현용이라 현행 추천 코드보다 우선순위가 낮다. [예전 벡터 검색 결정](../../decisions/004-script-score-over-knn.md)도 종료된 추천 실험의 근거로 보존한다.

## 판단이 서지 않는 항목과 승인 대기

실제 게시 자료에서 인용 오류가 몇 건인지, 외부 소비자가 과거 사유 코드를 참조하는지는 미확인이다. 이번에는 감사 결과만 기록했다. 버그 수정과 동작을 보존하는 정리, 기존 문서 변경은 각각 별도 작업으로 남긴다.
