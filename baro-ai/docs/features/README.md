# 바로팜 AI 기능 안내

감자를 검색하면 판매 상품 목록이 나온다. 감자를 장바구니에 담고 요리를 요청하면 서버는 쇼핑에서 현재 장바구니를 읽고, 저장된 재료명으로 레시피 원문을 찾아 부족 재료의 구매 후보를 붙인다. [상품 검색](keyword-search.md) · [장바구니 레시피](cart-recipe.md)

## 무엇을 바꾸려면 어디를 열까?

| 바꾸려는 동작 | 시작 파일 |
|---|---|
| 첫 추천이나 후속 채팅의 요청·응답 | [RecipeController](../../src/main/java/com/barofarm/ai/recipe/RecipeController.java) |
| 추천 순서, 빈 결과의 사유, 구매 카드 | [RecipeRecommendService](../../src/main/java/com/barofarm/ai/recipe/RecipeRecommendService.java) |
| 쇼핑 장바구니에서 상품 ID 읽기 | [recipe/cart](../../src/main/java/com/barofarm/ai/recipe/cart/) |
| 레시피 원문을 검색하거나 모델의 선택 근거 확인 | [recipe/source](../../src/main/java/com/barofarm/ai/recipe/source/) · [recipe/selection](../../src/main/java/com/barofarm/ai/recipe/selection/) |
| 장바구니 해석·원문 선택·구매 판정과 레시피 원문 게시 지시문 | [recipe/prompts](../../src/main/resources/recipe/prompts/) |
| 공통 재료명, 상품 색인, 동의어 제안·판정 지시문 | [ingredients/prompts](../../src/main/resources/ingredients/prompts/) · [형태 데이터](../../src/main/resources/ingredients/forms.json) |
| 상품 검색과 자동완성 | [search](../../src/main/java/com/barofarm/ai/search/) |
| 상품 이벤트·재색인과 재료명 추출 | [search/indexing](../../src/main/java/com/barofarm/ai/search/indexing/) |
| 요청에서 사용할 동의어 사전 읽기 | [PublishedIngredientAliases](../../src/main/java/com/barofarm/ai/ingredient/PublishedIngredientAliases.java) |
| 상품 변경·레시피 게시 후 사전 갱신과 재시도 | [ingredient/delta](../../src/main/java/com/barofarm/ai/ingredient/delta/) · [동의어 사전 계약](../specs/cart-recipe/ingredient-alias-dictionary.md) |
| 원문 게시와 로컬 추천 평가 | [cartrecipe 스크립트](../../scripts/cartrecipe/) |

새 코드는 같은 사용자 동작을 처리하는 폴더에 놓고 테스트에서도 그 경로를 따른다. 모델 지시문은 기능별 UTF-8 텍스트 파일에서 읽고, 요청 데이터의 JSON 직렬화와 응답 검증은 호출 코드에서 처리한다. 리뷰는 팀원 담당 패키지에서 관리한다. [모듈 실행 안내](../README.md)
