# OpenAI 연동과 상품 색인 전환

상품 임베딩과 레시피 호출의 기준 구현은 `main`의 `baro-ai/`에 있다.

| 경로 | 모델과 데이터 |
| --- | --- |
| 상품 색인·검색·추천 | `text-embedding-3-small`, 768차원, 물리 인덱스 `product` |
| 레시피·재료 해석 | `gpt-6-luna`, 구조화 출력, 요청 경로 3초·1회 |
| 리뷰 요약 | OpenAI `gpt-6-luna`, 배치 읽기 제한 30초·일시적 실패 최대 3회 |

## 모델 비교의 범위

기본 조합은 레시피 `gpt-6-luna`(추론 강도 `none`)와 상품 `text-embedding-3-small`(768차원)이다. 레시피 원문 검색에는 Elasticsearch 재료 구절 검색을 사용한다.

| 검증 시나리오 | 비교 조건 | 채택 기준 |
| --- | --- | --- |
| 원문 선택과 설명 | 평가용 앱에서 `BARO_RECIPE_CHOICE_MODEL=gpt-6.1-terra`를 설정한다. 상품명 해석과 구매 후보 판정은 Luna로 실행한다. 두 조건에 같은 원문 후보와 요청을 주고, 실제 요청에서도 3초 읽기 제한·단일 시도를 적용한다. | 전체 양성 요청 중 5초 안에 근거 있는 답을 받은 비율, 중대 오류 수, 유용한 답 한 건당 비용으로 판단한다. |
| 유사 상품 상위 3개 | 같은 판매 상품 목록을 Small과 Large로 각각 768차원으로 임베딩한다. 모델마다 독립된 평가용 벡터 집합에서 기준 상품 자체를 제외하고 코사인 유사도순으로 세 개를 뽑는다. | 채소 요청에서 과자처럼 명백히 다른 상품군이 나온 노출 수와 이를 한 번이라도 본 기준 상품 수를 센다. 손질·포장 차이는 단독 탈락 사유에서 제외한다. [사람 평가 기준](../vector-similarity/recommendation-evaluation.md) |

### 로컬 비교 실행

저장소 루트에서 `OPENAI_API_KEY`를 주입한 셸을 사용한다. 동일한 JAR로 아래 두 평가 앱을 실행한다. 대조군은 18108 포트에서 모델 환경변수를 생략하고 실험군은 18109에서 Terra를 지정한다. 새 평가 디렉터리를 정하고 포트별로 응답과 로그를 분리한다.

```bash
./gradlew :baro-ai:bootJar
docker compose -f baro-ai/docker/local/compose.recommendation.yml run --rm --build --no-deps \
  -p 127.0.0.1:18108:8092 -e LOGGING_LEVEL_COM_BAROFARM_AI_COMMON_LLM=DEBUG \
  -e LOGGING_LEVEL_COM_BAROFARM_AI_RECOMMEND_APPLICATION=DEBUG app
# 다른 터미널
docker compose -f baro-ai/docker/local/compose.recommendation.yml run --rm --no-deps \
  -p 127.0.0.1:18109:8092 -e LOGGING_LEVEL_COM_BAROFARM_AI_COMMON_LLM=DEBUG \
  -e LOGGING_LEVEL_COM_BAROFARM_AI_RECOMMEND_APPLICATION=DEBUG -e BARO_RECIPE_CHOICE_MODEL=gpt-6.1-terra app
```

상품 비교에는 판매 가능한 상품만 담긴 UTF-8 CSV의 `상품ID`와 `판매상품명` 열을 사용한다. 아래 명령은 두 모델에 고유 판매명을 보내고 모델별 상위 3개 ID·이름·코사인 점수와 입력 파일 해시를 표준 출력으로 반환한다. 평가용 벡터는 메모리에만 둔다. 실제 Elasticsearch의 검색 지연은 별도로 측정해야 한다.

```bash
python3 baro-ai/scripts/cartrecipe/compare_product_embeddings.py "$CATALOG_CSV" --query "$PRODUCT_ID"
```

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
| 2026-12-06 | 리뷰 요약과 평가 도구의 OpenAI 전환, 상품군 오노출 기준 반영 |
