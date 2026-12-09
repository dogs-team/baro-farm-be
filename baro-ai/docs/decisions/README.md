# Decisions — 아키텍처 결정 기록

되돌리기 비싼 선택을 남긴다. `{{결정 기록}}` 슬롯의 기본값.

- 템플릿: [`docs/templates/explanation-doc.md`](../templates/explanation-doc.md)의 "아키텍처 결정 기록" 채움 예 — ADR은 설명 유형이다
- 파일명: `{번호}-{kebab-case}.md` (예: `001-db-engine.md`)
- 한 번 `확정`된 결정은 새 결정으로만 뒤집는다 — 조용히 수정하지 않는다
- `core-guardrails.md` ⛔ §1이 이 폴더를 구현보다 우선하는 근거로 삼는다

2026년 9월 자유 생성 당시의 [상품 재료명 사전 추출 결정](002-ingredient-name-at-index-time.md), 11월 [원문 추천 API](../specs/cart-recipe/recipe-retrieval-evaluation.md), 현재 [상품·원문 색인 시 추출과 이름 대조](../specs/cart-recipe/product-ingredient-search.md)를 차례로 확인할 수 있다.

[Gemini 전환 기록](003-gemini-migration.md)은 당시의 모델 선택 근거를 보관한다. 현재 로컬 Docker의 상품 재료명 추출과 레시피 호출은 [OpenAI 연동 명세](../specs/cross-cutting/openai-dev-integration.md)를 따른다.
