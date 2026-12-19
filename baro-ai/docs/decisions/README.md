# Decisions — 아키텍처 결정 기록

되돌리기 비싼 선택을 남긴다. `{{결정 기록}}` 슬롯의 기본값.

- 템플릿: [`docs/templates/explanation-doc.md`](../templates/explanation-doc.md)의 "아키텍처 결정 기록" 채움 예 — ADR은 설명 유형이다
- 파일명: `{번호}-{kebab-case}.md` (예: `001-db-engine.md`)
- 한 번 `확정`된 결정은 새 결정으로만 뒤집는다 — 조용히 수정하지 않는다
- `core-guardrails.md` ⛔ §1이 이 폴더를 구현보다 우선하는 근거로 삼는다

2026년 9월 자유 생성 당시의 [상품 재료명 사전 추출 결정](002-ingredient-name-at-index-time.md), 11월 [원문 추천 API](../specs/cart-recipe/recipe-retrieval-evaluation.md), 현재 [상품·원문 색인 시 추출과 이름 대조](../specs/cart-recipe/product-ingredient-search.md)를 차례로 확인할 수 있다.

[Gemini 전환 기록](003-gemini-migration.md)은 당시의 모델 선택 근거를 보관한다. 현재 로컬 Docker의 상품 재료명 추출과 레시피 호출은 [OpenAI 연동 명세](../specs/cross-cutting/openai-dev-integration.md)를 따른다.

[선택 재료 검색 결정](005-cart-recipe-selection.md)은 공공 레시피 후보의 희소성과 선택·보유·필수 조건을 구분한 이유를 기록한다.

[전체 장바구니와 필수 자연어 요청](006-cart-recipe-query.md)은 재료 선택을 없앤 근거와 비용을 정리한다.

[레시피 조건 해석과 서버 검증의 책임 분리](007-cart-recipe-condition-validation.md)는 제외 의도를 다시 판정하던 두 검사를 실험용으로 분리한 이유와 비용을 기록한다.

[장바구니 레시피 맞춤형 RAG 기본 통합](008-cart-recipe-rag.md)에서 검색과 생성의 선택 근거를 확인한다.
