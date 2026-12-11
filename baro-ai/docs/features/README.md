# 바로팜 AI 기능 안내

감자를 검색하면 판매 상품 목록이 나온다. 감자를 장바구니에 담고 요리를 요청하면 서버는 쇼핑에서 현재 장바구니를 읽고, 저장된 재료명으로 레시피 원문을 찾아 부족 재료의 구매 후보를 붙인다. [상품 검색](keyword-search.md) · [장바구니 레시피](cart-recipe.md)

## 장바구니 추천 코드를 처음 읽는 순서

1. [RecipeController](../../src/main/java/com/barofarm/ai/recipe/controller/RecipeController.java)에서 요청을 받는다. 후속 질문에는 [ChatRequest](../../src/main/java/com/barofarm/ai/recipe/dto/ChatRequest.java)로 발화와 현재 레시피 ID가 들어온다.
2. [RecipeRecommendService](../../src/main/java/com/barofarm/ai/recipe/service/RecipeRecommendService.java)가 [CartClient](../../src/main/java/com/barofarm/ai/recipe/client/CartClient.java)로 장바구니를 읽고 상품 검색 서비스에서 판매 정보를 가져온다.
3. [RecipeRepository](../../src/main/java/com/barofarm/ai/recipe/repository/RecipeRepository.java)가 조건에 맞는 [레시피 원문](../../src/main/java/com/barofarm/ai/recipe/document/RecipeDocument.java)을 최대 세 편 찾는다. 현재 요리에 대한 질문이면 해당 원문을 다시 읽을 수 있다.
4. [RecipeAiService](../../src/main/java/com/barofarm/ai/recipe/service/RecipeAiService.java)가 모델에 요청하고 [RecipeChoiceValidator](../../src/main/java/com/barofarm/ai/recipe/service/RecipeChoiceValidator.java)가 답변의 근거를 원문과 대조한다. 모델이 답할 형식은 [schema](../../src/main/java/com/barofarm/ai/recipe/schema/), 사용자가 받을 응답은 [dto](../../src/main/java/com/barofarm/ai/recipe/dto/)에 있다.

## 무엇을 바꾸려면 어디를 열까?

| 바꾸려는 동작 | 시작 파일 |
|---|---|
| 레시피 공개 등록과 원문 검증 | [RecipeRegistrationController](../../src/main/java/com/barofarm/ai/recipe/controller/RecipeRegistrationController.java) · [RecipeRegistrationService](../../src/main/java/com/barofarm/ai/recipe/service/RecipeRegistrationService.java) · [IngredientExtractionService](../../src/main/java/com/barofarm/ai/ingredient/service/IngredientExtractionService.java) · [RegisteredRecipeRepository](../../src/main/java/com/barofarm/ai/recipe/repository/RegisteredRecipeRepository.java) |
| 첫 추천이나 후속 채팅의 요청·응답 | [RecipeController](../../src/main/java/com/barofarm/ai/recipe/controller/RecipeController.java) |
| 추천 순서, 빈 결과의 사유, 구매 카드 | [RecipeRecommendService](../../src/main/java/com/barofarm/ai/recipe/service/RecipeRecommendService.java) |
| 쇼핑 장바구니에서 상품 ID 읽기 | [CartClient](../../src/main/java/com/barofarm/ai/recipe/client/CartClient.java) |
| 레시피 원문을 검색하거나 모델의 선택 근거 확인 | [RecipeRepository](../../src/main/java/com/barofarm/ai/recipe/repository/RecipeRepository.java) · [RecipeAiService](../../src/main/java/com/barofarm/ai/recipe/service/RecipeAiService.java) |
| 장바구니 해석·원문 선택·구매 판정 지시문 | [RecipePrompts](../../src/main/java/com/barofarm/ai/recipe/prompt/RecipePrompts.java) |
| 상품·레시피 원문 재료명 추출과 동의어 제안·판정 지시문 | [IngredientPrompts](../../src/main/java/com/barofarm/ai/ingredient/prompt/IngredientPrompts.java) · [형태 데이터](../../src/main/resources/ingredients/forms.json) |
| 상품 검색과 자동완성 | [SearchController](../../src/main/java/com/barofarm/ai/search/controller/SearchController.java) · [ProductSearchService](../../src/main/java/com/barofarm/ai/search/service/ProductSearchService.java) · [ProductAutocompleteService](../../src/main/java/com/barofarm/ai/search/service/ProductAutocompleteService.java) |
| 상품 검색 조건과 실제 조회 | [ProductQueryFactory](../../src/main/java/com/barofarm/ai/search/repository/ProductQueryFactory.java) · [ProductQueryRepository](../../src/main/java/com/barofarm/ai/search/repository/ProductQueryRepository.java) |
| 식재료 사전의 관리자 요청과 저장 | [IngredientAdminController](../../src/main/java/com/barofarm/ai/ingredient/controller/IngredientAdminController.java) · [IngredientAdminService](../../src/main/java/com/barofarm/ai/ingredient/service/IngredientAdminService.java) · [IngredientAliasRepository](../../src/main/java/com/barofarm/ai/ingredient/repository/IngredientAliasRepository.java) |
| 상품 이벤트·재색인과 재료명 추출 | [ProductEventConsumer](../../src/main/java/com/barofarm/ai/search/consumer/ProductEventConsumer.java) · [ProductReindexService](../../src/main/java/com/barofarm/ai/search/service/ProductReindexService.java) · [ProductIngredientIndexer](../../src/main/java/com/barofarm/ai/search/service/ProductIngredientIndexer.java) |
| 요청에서 사용할 동의어 사전 읽기 | [PublishedIngredientAliases](../../src/main/java/com/barofarm/ai/ingredient/service/PublishedIngredientAliases.java) |
| 상품 변경·레시피 게시 후 사전 갱신과 재시도 | [AliasChangeListener](../../src/main/java/com/barofarm/ai/ingredient/listener/AliasChangeListener.java) · [IngredientAliasUpdateService](../../src/main/java/com/barofarm/ai/ingredient/service/IngredientAliasUpdateService.java) · [동의어 사전 계약](../specs/cart-recipe/ingredient-alias-dictionary.md) |
| 원문 게시와 로컬 추천 평가 | [원문 적재와 게시](../../scripts/data_setup/import_source.py) · [장바구니 평가](../../scripts/evaluation/evaluate_baskets.py) |

## 식재료 사전은 언제 바뀔까?

예전 폴더 이름 `delta`는 직전 처리 이후 달라진 부분을 뜻한다. 예를 들어 계란 상품 하나를 추가하면 [변경 알림 수신기](../../src/main/java/com/barofarm/ai/ingredient/listener/AliasChangeListener.java)가 [사전 갱신 서비스](../../src/main/java/com/barofarm/ai/ingredient/service/IngredientAliasUpdateService.java)를 깨운다. 서비스는 달라진 상품과 관련된 이름을 확인하고, ‘계란’과 ‘달걀’처럼 같은 재료를 가리키는 이름의 근거를 다시 검토한다. 기존 저장 데이터에서 `delta`는 마지막으로 처리한 위치와 버전 정보를 담는 필드다.

## 레시피 한 편을 등록하거나 공공데이터를 교체할 때

[공개 등록](../specs/cart-recipe/recipe-registration.md)은 `POST /api/v1/recipes`로 제목, 재료표, 순서를 받는다. Java가 모델에 재료표와 조리 순서를 보내고, 응답의 인용을 원문에서 확인한 뒤 [사용자 글 저장소](../../src/main/java/com/barofarm/ai/recipe/repository/RegisteredRecipeRepository.java)에 한 편을 추가한다. 등록이 끝나면 다른 사람도 추천받을 수 있다. 공용 사전 갱신을 켜 둔 환경에서는 기존 검증을 거쳐 동의어를 갱신한다.

[관리자 게시 도구](../../scripts/README.md)는 공공데이터 목록 전체를 교체한다. 공공데이터가 726편일 때 감자볶음을 한 편 등록하면 727편에서 추천한다. 이후 공공데이터를 800편으로 갱신하면 감자볶음까지 합쳐 801편이 된다.

[원문 게시 도구](../../scripts/data_setup/import_source.py)의 `publish-recipes` 명령은 처음 재료를 추출할 때 JDK(Java Development Kit) 21의 `java`로 `IngredientPrompts.java`를 실행한다. [재료 추출기](../../scripts/data_setup/normalize_ingredients.py)가 출력된 공통 규칙과 레시피 지시문을 같은 프로세스에서 재사용한다. 이미 게시한 원문으로 추천을 받을 때는 Python이나 별도 Java 프로세스를 실행하지 않는다.

## 코드 위치

새 코드는 같은 사용자 동작을 처리하는 폴더에 놓고 테스트에서도 그 경로를 따른다. 모델 지시문은 위 두 Java 클래스에 상수로 선언한다. 요청 데이터의 JSON 직렬화와 응답 검증은 호출 코드에서 처리한다. 리뷰는 팀원 담당 패키지에서 관리한다. [모듈 실행 안내](../README.md)
