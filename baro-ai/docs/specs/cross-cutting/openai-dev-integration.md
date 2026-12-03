# OpenAI 연동과 상품 색인 전환

상품 임베딩과 레시피 호출의 기준 구현은 `main`의 `baro-ai/`에 있다.

| 경로 | 모델과 데이터 |
| --- | --- |
| 상품 색인·검색·추천 | `text-embedding-3-small`, 768차원, 물리 인덱스 `product` |
| 레시피·재료 해석 | `gpt-6-luna`, 구조화 출력, 요청 경로 3초·1회 |
| 리뷰 요약 | 기존 Gemini 채팅 클라이언트 |

로컬 Docker는 `OPENAI_API_KEY`를 실행 시 주입받는다. 이 Mac에서는 로그인 키체인의 서비스 이름이 `baro-farm-dev.openai`, 계정이 macOS 로그인 사용자명이다. 키체인 접근 앱에서 서비스 이름을 검색하면 찾을 수 있다. 새 환경에서는 해당 환경에서 만든 상품 벡터의 생성 모델과 차원을 먼저 확인한다. [로컬 실행](../../../scripts/localstub/README.md#openai-상품-추천-앱)

## 개발 프로필에서 확인했던 결과

아래 측정은 단일 인덱스로 통합하기 전 로컬 환경의 기록이다.

| 항목 | 확인한 결과 |
| --- | --- |
| 채팅 | `gpt-6-luna`의 예제 응답은 HTTP 200이었고 요청한 JSON을 2.31초에 반환했다. |
| 임베딩 | `text-embedding-3-small`의 예제 응답은 HTTP 200이었고 768차원 벡터를 2.64초에 반환했다. |
| 상품 재색인 | 쇼핑 카탈로그 21,261건을 213페이지로 읽었다. `product-openai`의 상품과 벡터가 각각 21,261건이다. 쇼핑 목록 조회가 시간 초과된 뒤 11,400건을 보존하고 115번째 페이지부터 이어서 처리했다. |
| 유사 상품 추천 | 사과 상품으로 호출했을 때 서로 다른 후보 3건을 받았다. 기준 상품은 후보에 포함되지 않았다. |
| 원본 인덱스 확인 | 색인 전후 `product`에서 상품 21,261건과 벡터 1,983건을 각각 확인했다. |

## 관련 문서

- [Gemini 전환 결정](../../decisions/003-gemini-migration.md)
- [상품 인덱스 매핑](../../ELASTICSEARCH_SEARCH_EMBEDDING_ARCHITECTURE.md)
- [Spring AI 1.1.8 채팅 옵션](https://github.com/spring-projects/spring-ai/blob/v1.1.8/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatOptions.java)
- [OpenAI `gpt-6-luna`](https://developers.openai.com/api/docs/models/gpt-6-luna)
- [OpenAI 임베딩 차원 설정](https://developers.openai.com/api/docs/guides/embeddings)

## 변경 이력

| 날짜 | 변경 |
| --- | --- |
| 2026-12-03 | 사용자 승인과 로컬 실제 호출·재색인 검증 |
