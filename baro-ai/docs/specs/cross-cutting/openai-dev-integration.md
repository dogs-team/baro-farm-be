# OpenAI 연동과 상품 색인 전환

상품 임베딩과 레시피 호출의 기준 구현은 `main`의 `baro-ai/`에 있다.

| 경로 | 모델과 데이터 |
| --- | --- |
| 상품 색인·검색·추천 | `text-embedding-3-small`, 768차원, 물리 인덱스 `product` |
| 레시피·재료 해석 | `gpt-6-luna`, 구조화 출력, 요청 경로 3초·1회 |
| 리뷰 요약 | 기존 Gemini 채팅 클라이언트 |

팀 배포는 Kubernetes의 `default/baro-ai-secrets`에 있는 `BARO_AI_OPENAI_KEY`를 앱의 `OPENAI_API_KEY`에 연결한다. 팀 담당자는 새 버전을 가동하기 전에 해당 키의 사용 권한과 운영 색인의 모델을 확인한다. 기존 Gemini 벡터와 OpenAI 벡터는 차원이 같아도 서로 비교할 수 없다. 쓰기를 중지하고, 같은 환경에서 생성한 OpenAI 상품 색인의 ID·벡터 수와 대표 목록의 원본 행을 대조한 뒤 교체한다. 운영 카탈로그에 맞는 OpenAI 색인이 없으면 그 환경의 쇼핑 원본으로 새 색인을 먼저 구축한다. 전체 벡터와 상품 ID 대조가 끝난 물리 인덱스에 `mappings._meta.embedding_model=text-embedding-3-small`을 기록한다. 이미지 게시 전 GitHub Actions가 팀 클러스터에서 이 값과 768차원 매핑, Secret 키의 존재를 확인한다. 교체 중에는 기존 앱의 상품 색인 쓰기를 중지하고 새 버전 준비 후 재개한다.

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
