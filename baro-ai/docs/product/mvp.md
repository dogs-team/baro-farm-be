# MVP 범위 — baro-ai

baro-ai가 지금 무엇을 제공하고, 무엇을 아직 제공하지 않는지의 SSOT. 새 기능을 시작하기 전에 이미 In Scope인지, 아직 손대지 않은 영역인지 여기서 먼저 확인한다. 현재 제공하는 기능을 기준으로 확인한다.

## 언제 이 문서를 보는가

- 새 기능이 baro-ai MVP 범위에 들어가는지 판단할 때
- "이거 이미 되는 거 아니야?"를 코드 확인 전에 먼저 걸러낼 때

## In Scope (구현 완료)

| 작업 단위 | 제공하는 것 | 스펙 |
|-----------|-------------|------|
| 공개 레시피 등록 | 한 편씩 등록하고 모든 사용자의 추천과 공용 재료 사전에 반영 | [레시피 등록 계약](../specs/cart-recipe/recipe-registration.md) |
| 장바구니 레시피 | 장바구니로 원문 1편과 구매 카드를 찾는 첫 추천·후속 채팅 | [원문 추천 계약](../specs/cart-recipe/recipe-retrieval-evaluation.md) |
| 키워드 검색 | 상품 이벤트 색인, 키워드 검색 API, 자동완성 API, **재색인 관리 API**(2026-09-09, 한 요청에 한 페이지) | [`product-search-and-autocomplete.md`](../specs/keyword-search/product-search-and-autocomplete.md) |
| 로컬 쇼핑 카탈로그 | 판매 대상 21,261개의 하위 카테고리를 쇼핑 DB와 ES에 연결한다. | [상품별 분류 및 제외 내역](catalog-categories.md) |
| review (팀원 소유) | 리뷰 감정분석·베스트 리뷰·요약 | [`REVIEW_ANALYSIS_PHASES.md`](../REVIEW_ANALYSIS_PHASES.md)(Phase 0·1 완료, 스펙은 아직 `docs/specs/`에 없음) |

## Out of Scope / 미정

| 기능 | 상태 | 비고 |
|------|------|------|
| 범용 쇼핑 챗봇 | 범위 밖 | 장바구니 레시피에 한해 첫 추천과 후속 채팅을 구현했다. 실제 쇼핑몰 화면 연결은 별도다. |
| 검색 결과 정렬 옵션(가격순 등) | Out of scope | 현재 관련도순 고정 |
| 추천·검색 결과 캐싱(Redis 등) | Out of scope | 자동완성만 로컬 캐시. 근거: [`decisions/001`](../decisions/001-autocomplete-caching.md). Redis는 baro-ai에 없다 |
| 리뷰 Aspect별 분석 | Out of scope | REVIEW_ANALYSIS_PHASES.md Phase 3 |

## 이 문서에 없는 것

우선순위는 프로젝트의 GitHub 이슈에서 확인한다.

## 관련 문서

- [`docs/features/`](../features/README.md) — 작업 단위별 기능·기술 설명
- [`docs/specs/README.md`](../specs/README.md) — 작업 단위 ↔ 코드 ↔ 외부 모듈 매핑

## 변경 이력

| 날짜 | 변경 |
|------|------|
| 2026-09-04 | 초안 — 코드베이스 기준으로 In/Out 정리 |
| 2026-09-04 | 작업 단위 4개 기준으로 재편, Redis 캐싱·재색인·주문 취소 항목 추가 |
