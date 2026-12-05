# 실제 도매 상품으로 장바구니 추천 확인하기

로컬 쇼핑 서비스를 사용할 수 있을 때는 실제 장바구니와 상품 상세 API로 확인한다. 쇼핑 서비스 없이 추천 경로만 확인할 때는 장바구니 스텁을 사용한다.

## Docker에서 실제 쇼핑 상품 상세 열기

도매 상품을 적재한 개발 환경에서는 다음 컨테이너를 사용한다. 포트는 모두 개발 PC의 루프백 주소에만 공개한다.

| 용도 | 컨테이너 | 호스트 포트 | 데이터 볼륨 |
| --- | --- | --- | --- |
| 쇼핑 API | `baro-shopping-recipe-app` | 18083 | 아래에서 빌드한 JAR를 읽기 전용으로 연결 |
| 쇼핑 MySQL | `baro-shopping-recipe-mysql` | 13307 | `baro-shopping-recipe-data` |
| 레시피·상품 검색 | `baro-ai-recipe-es` | 19200 | `baro-ai-recipe-es-data` |
| 수집한 원문 MySQL | `baro-ai-recipe-mysql` | 비공개 | `baro-ai-recipe-mysql-data` |

쇼핑 컨테이너가 이미 만들어져 있으면 `docker start baro-shopping-recipe-app`으로 실행한다. 아래 요청은 구매 카드의 상품 ID로 쇼핑 DB에 저장된 상품을 읽는다.

```bash
curl -fsS http://127.0.0.1:18083/api/v1/products/73712403-cf25-52e9-affb-6725e02c0e6d
```

이 도매 스냅샷에서 응답의 `data.productName`은 `감자/수미`, `price`는 1750, `productStatus`는 `ON_SALE`이다. 호스트에서 AI 서비스를 실행할 때는 `SHOPPING_SERVICE_URL=http://127.0.0.1:18083`을 지정한다.

### 쇼핑 컨테이너를 처음 만들 때

Docker Desktop에서 쇼핑 DB가 13307 포트로 열려 있고 도매 상품 적재가 끝난 상태에서 진행한다. 저장소 루트에서 쇼핑 모듈을 빌드하고 `RECIPE_MYSQL_ENV`에는 적재 때 사용한 `MYSQL_PASSWORD=...` 파일의 절대 경로를 지정한다. 쇼핑 앱은 이미지 안에서 `host.docker.internal`을 통해 기존 DB에 연결한다. 같은 PC에서 쇼핑 앱을 18082에 띄웠더라도 두 앱을 함께 조회할 수 있다.

```bash
./gradlew :baro-shopping:bootJar
export RECIPE_MYSQL_ENV=/absolute/path/to/shopping-mysql-local.env
SHOPPING_JAR="$PWD/baro-shopping/build/libs/baro-shopping-0.0.1-SNAPSHOT.jar"
SHOPPING_VOLUME="baro-shopping-runtime-$(shasum -a 256 "$SHOPPING_JAR" | cut -c1-16)"
docker volume create "$SHOPPING_VOLUME"
docker run --rm --network none \
  --mount "type=bind,source=$SHOPPING_JAR,target=/source.jar,readonly" \
  --mount "type=volume,source=$SHOPPING_VOLUME,target=/runtime" \
  eclipse-temurin:21-jre sh -ec 'test -f /runtime/app.jar || cp /source.jar /runtime/app.jar; cmp /source.jar /runtime/app.jar'
docker run -d --name baro-shopping-recipe-app \
  -p 127.0.0.1:18083:8082 \
  --mount "type=volume,source=$SHOPPING_VOLUME,target=/runtime,readonly" \
  --env-file "$RECIPE_MYSQL_ENV" \
  -e SPRING_PROFILES_ACTIVE=prod -e SPRING_CLOUD_CONFIG_ENABLED=false \
  -e SPRING_CONFIG_IMPORT=optional:classpath:/recipe-local.yml \
  -e 'SPRING_DATASOURCE_URL=jdbc:mysql://host.docker.internal:13307/baro_shopping?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Seoul' \
  -e SPRING_DATASOURCE_USERNAME=baro_recipe_app -e 'SPRING_DATASOURCE_PASSWORD=${MYSQL_PASSWORD}' \
  -e SPRING_JPA_HIBERNATE_DDL_AUTO=validate -e SPRING_JPA_SHOW_SQL=false \
  -e KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19093 -e SPRING_KAFKA_LISTENER_AUTO_STARTUP=false -e SPRING_KAFKA_ADMIN_AUTO_CREATE=false \
  -e HISTORY_LOG_ENABLED=false -e CLOUD_AWS_S3_LOG_UPLOAD_ENABLED=false \
  -e AWS_ACCESS_KEY=local -e AWS_SECRET_KEY=local -e AWS_S3_BUCKET_NAME=local \
  eclipse-temurin:21-jre java -Xmx320m -jar /runtime/app.jar
```

실행할 JAR는 파일 체크섬별 Docker 볼륨에 보관한다. 실행 중인 JVM이 나중에 클래스를 읽을 때도 같은 파일을 사용하므로 다른 브랜치의 `bootJar`를 빌드하면서 두 버전을 비교할 수 있다. 위 설정은 DB에 이미 있는 스키마를 검사한다. 구매 카드에서 상품 상세를 열 때 사용하는 읽기 경로만 확인했으며 주문·이벤트 처리는 별도 통합 환경에서 검증한다. [로컬 ES·Kafka Compose](../../docker/local/docker-compose.yml)는 9201·9093 포트를 사용하는 별도의 검색 테스트 환경이다.

## Docker에서 AI 조회 API 확인하기

이미 구성한 환경에서는 쇼핑 앱과 검색 서버가 실행 중인 상태에서 다음 두 컨테이너를 시작한다.

```bash
docker start baro-ai-recipe-app baro-ai-recipe-http
curl -fsS http://127.0.0.1:18092/actuator/health
curl -fsSG http://127.0.0.1:18092/api/v1/search --data-urlencode 'q=감자' --data 'size=2'
curl -fsSG http://127.0.0.1:18092/api/v1/search/autocomplete --data-urlencode 'q=감자' --data 'size=2'
```

브라우저에서 `http://127.0.0.1:18092`로 보내는 GET은 로컬 Nginx가 AI 앱에 전달한다. AI 앱은 검색 서버와 쇼핑 앱을 내부 네트워크에서 직접 조회한다. 실제 모델 키나 Kafka가 필요 없는 조회 경로를 점검하는 구성이다. 기존 레시피 GET에 빈 장바구니를 주면 쇼핑 앱을 거쳐 `EMPTY_CART`가 돌아온다. URL과 `X-User-Id`의 사용자가 다르면 403을 반환한다. 장바구니에 상품을 넣고 모델 응답까지 확인하려면 모델 호출이 가능한 별도 구성이 필요하다.

도매 데이터 적재 직후에는 위 일반 검색이 500이었다. 쇼핑 이벤트는 `2026-07-30T15:00:00.123Z`처럼 밀리초를 쓰고, 도매 적재기는 `2026-07-31T00:00:00+09:00`처럼 초까지만 기록한다. 상품 시간 필드가 두 표기를 모두 읽게 변경하고 AI 앱을 다시 띄우자 같은 검색에서 `감자/홍감자` 2건을 200으로 받았다. [상품 시간 필드](../../src/main/java/com/barofarm/ai/search/domain/ProductDocument.java) · [날짜 호환성 회귀 테스트](../../src/test/java/com/barofarm/ai/search/application/ProductIndexServiceTest.java)

### AI 조회 환경을 처음 만들 때

쇼핑 컨테이너와 ES가 실행 중인 Docker Desktop에서 아래를 한 번 실행한다. 내부 네트워크로 AI 앱의 외부 발신을 막고 호스트에서는 18092 포트의 GET만 받는다. `SPRING_DATA_ELASTICSEARCH_SKIP_REPOSITORY_INIT`은 기동 시 Spring Data가 수집 데이터의 색인과 매핑을 자동 생성하지 않도록 한다. 원문 MySQL은 이 네트워크에 연결할 필요가 없다.

개인화 GET은 사용자 행동이 없어도 빈 행동 인덱스를 조회한다. 새 ES에서 아래 첫 요청이 404이면 PUT을 한 번 실행한다. 200이면 이미 인덱스가 있으므로 이미지 빌드로 넘어간다. 이 매핑은 현재 `UserBehaviorLogDocument`에서 Spring Data가 생성한 값이다. [행동 문서](../../src/main/java/com/barofarm/ai/log/domain/UserBehaviorLogDocument.java)

```bash
curl -sS -I -w '%{http_code}\n' -o /dev/null http://127.0.0.1:19200/user_behavior_logs
curl -fsS -X PUT http://127.0.0.1:19200/user_behavior_logs \
  -H 'Content-Type: application/json' --data-binary @- <<'JSON'
{
  "settings": {"number_of_shards": 1, "number_of_replicas": 0},
  "mappings": {"properties": {
    "_class": {"type": "keyword", "index": false, "doc_values": false},
    "userId": {"type": "keyword"}, "productId": {"type": "keyword"},
    "productName": {"type": "text", "analyzer": "nori"}, "eventType": {"type": "keyword"},
    "occurredAt": {"type": "date", "format": "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"}
  }}
}
JSON
```

AI JAR를 이미지에 복사해 실행한다. Gradle 빌드 출력을 실행 중 컨테이너에 직접 연결하면 다음 빌드 때 파일 내용이 바뀌어 이미 떠 있는 앱의 클래스 로딩이 실패할 수 있다.

```bash
./gradlew :baro-ai:bootJar
docker build -t baro-ai-recipe-runtime:local -f - baro-ai/build/libs <<'DOCKERFILE'
FROM eclipse-temurin:21-jre
COPY baro-ai-0.0.1-SNAPSHOT.jar /app.jar
ENTRYPOINT ["java", "-Xmx384m", "-jar", "/app.jar"]
DOCKERFILE
docker network create --internal baro-recipe-private
docker network connect baro-recipe-private baro-ai-recipe-es
docker network connect baro-recipe-private baro-shopping-recipe-app
docker run -d --name baro-ai-recipe-app --network baro-recipe-private \
  --log-opt max-size=5m --log-opt max-file=2 \
  -e ELASTICSEARCH_URIS=http://baro-ai-recipe-es:9200 -e SHOPPING_SERVICE_URL=http://baro-shopping-recipe-app:8082 \
  -e SPRING_DATA_ELASTICSEARCH_SKIP_REPOSITORY_INIT=true -e BEST_REVIEW_BATCH_CRON=- \
  -e SPRING_CLOUD_CONFIG_ENABLED=false -e EUREKA_CLIENT_ENABLED=false -e CLOUD_AWS_S3_LOG_UPLOAD_ENABLED=false \
  -e KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:9092 -e SPRING_KAFKA_LISTENER_AUTO_STARTUP=false \
  -e SPRING_KAFKA_ADMIN_AUTO_CREATE=false -e LOGGING_LEVEL_ORG_APACHE_KAFKA=ERROR \
  -e OPENAI_API_KEY=local-readonly-placeholder \
  baro-ai-recipe-runtime:local
docker create --name baro-ai-recipe-http -p 127.0.0.1:18092:80 \
  --log-opt max-size=2m --log-opt max-file=2 nginx:1.27-alpine \
  sh -c 'echo "server { listen 80; location / { limit_except GET { deny all; } proxy_pass http://baro-ai-recipe-app:8092; } }" >/etc/nginx/conf.d/default.conf && exec nginx -g "daemon off;"'
docker network connect baro-recipe-private baro-ai-recipe-http
docker start baro-ai-recipe-http
```

### 도매 상품 추천을 다시 확인하기

다음 상품 ID는 위 도매 스냅샷의 감자 상품이며, 이 사용자 ID는 실제 활동이 없는 로컬 검증 값이다.

```bash
curl -fsS 'http://127.0.0.1:18092/api/v1/recommendations/similar/73712403-cf25-52e9-affb-6725e02c0e6d?topK=3'
curl -fsS -H 'X-User-Id: 9123e478-d8c7-4102-bbab-6c365540d8b4' \
  'http://127.0.0.1:18092/api/v1/recommendations/personalized/9123e478-d8c7-4102-bbab-6c365540d8b4?topK=3'
```

2026-11-30 중복 통합 전 기존 GET을 가진 개발 빌드에서 도매 상품 237,241건 중 192,536건에 벡터가 있었다. 감자·양파·사과 상품 각각으로 1건과 3건을 요청해 기준 상품 자신이 빠졌는지, 각 추천이 실제 판매 가능한 쇼핑 상세로 열리는지 확인했다. 0건과 51건 요청은 모두 HTTP 400이었다. 이 측정 당시에는 같은 이름의 다른 판매 등록도 추천 결과에 포함됐다. 이후 대표 상품으로 통합했다. [현재 상품 수와 카테고리](../../docs/product/catalog-categories.md)

공유 개발 환경의 개인화는 행동 0건에서 HTTP 200과 빈 목록을 반환했다. 상품과 이력이 있는 경로는 같은 앱 이미지·별도 Elasticsearch에 원본 상품 47건을 복사해 확인했다. 유효한 벡터가 없는 상품 3개의 행동은 빈 목록이었다. 상품 3개에 주문 확정·담기·수량 변경을 각각 적용했을 때, 감자 이력의 1위는 ‘감자/홍감자’, 사과 이력의 1위는 ‘사과/시나노골드’였다. 두 결과는 후보 벡터의 코사인 유사도를 별도로 계산한 1위와 같았고, 본인이 이미 경험한 상품은 제외됐다. 각 추천에서 1위 상품의 격리 사본을 품절로 바꾸면 추천에서 빠졌다. 이 결과는 순위 계산과 구매 가능 여부의 회귀 확인이며 사용자 선호도 측정은 별도 평가가 필요하다.

확인한 ID·추천 상세·점수는 로컬 결과 `baro-ai/build/cartrecipe-evaluation/legacy-recommend-regression.json`에 기록했다. 공유 로컬 행동 인덱스는 검증 전후 모두 0건이었다.

## OpenAI 상품 추천 앱

저장소 루트에서 아래 명령을 실행하면 로컬 상품·레시피 Elasticsearch(19200)와 쇼핑 서비스(18083)에 연결된다. 로그인 키체인의 서비스 이름은 `baro-farm-dev.openai`다. 추천 API는 `http://127.0.0.1:18098`에서 확인한다. 읽기 전용 로컬 실행이므로 상품 이벤트와 리뷰 배치를 중지한다.

```bash
./gradlew :baro-ai:bootJar
(
  set -e
  OPENAI_API_KEY="$(security find-generic-password -a "$USER" -s baro-farm-dev.openai -w)"
  export OPENAI_API_KEY
  docker compose -f baro-ai/docker/local/compose.recommendation.yml up --build -d
)
```

## 실제 모델을 사용하는 RAG 평가 앱

현재 추천 앱의 API 명세는 [18098의 Swagger UI](http://127.0.0.1:18098/swagger-ui/index.html)에서 확인한다. 저장소 루트에서 `python3 baro-ai/scripts/cartrecipe/response_viewer.py`를 실행하면 [응답 확인 화면](http://127.0.0.1:18107/)이 이 앱으로 요청을 보낸다. 이전 측정에 사용한 18092·18095·18096·18097의 응답은 당시 빌드의 기록이다.

가공 상태와 일부 미조회 장바구니의 구매 카드 보류 기준을 반영한 최종 빌드에서 API 명세와 응답 화면이 모두 200을 반환했다. 실제 고사리 장바구니의 첫 추천은 3.9초 뒤 ‘고사리나물’이었으며 보유 재료는 ‘고사리’였다.

직전 빌드에서 ‘고사리/건고사리’를 담아 첫 추천 ‘고사리나물’을 받고, ‘양파 없는 다른 요리’를 보내 ‘마른 나물 찹쌀전’을 받았다. 갈치를 담은 별도 장바구니에서는 ‘갈치생강구이’의 ‘생강 1톨’에 ‘생강/깐생강’과 ‘생강/생강(일반)’ 두 상품이 연결됐다. 두 상세 페이지의 ID·판매명·가격·판매 상태를 응답과 대조했다. 다른 호출에서는 모델 제공처가 503을 반환해 구매 카드만 비었고, 원문 선택 단계에서 같은 오류가 나면 `GENERATION_FAILED`를 반환했다. 설명이 없는 ‘골든에그 4kg’만 담았을 때는 보유 재료가 비어 있고 이유는 `NO_IDENTIFIED_INGREDIENT`였다. ‘깐양파 10kg’은 도매 원본의 잘못된 품목 ‘사과’와 관계없이 보유 재료 ‘양파’와 돼지양념볶음을 반환했다. 이 기록은 해당 시점의 호출 결과다.

아래 `BUYER_ID`에는 테스트할 장바구니 소유자의 UUID를 넣는다. 첫 조회와 후속 채팅 모두 같은 사용자 헤더를 보낸다.

```bash
curl -fsS -H "X-User-Id: $BUYER_ID" \
  "http://127.0.0.1:18098/api/v1/recommendations/recipes/$BUYER_ID"
curl -fsS -H "X-User-Id: $BUYER_ID" -H 'Content-Type: application/json' \
  --data '{"messages":["양파 없는 다른 요리를 추천해줘"],"currentRecipeId":null}' \
  "http://127.0.0.1:18098/api/v1/recommendations/recipes/$BUYER_ID/chat"
```

직전 요리에 대한 질문이면 첫 응답의 `source.recipeId`를 `currentRecipeId`에 넣고, 같은 대화에서 누적한 발화를 `messages`에 전달한다. 18096에서 빈 장바구니는 GET·POST 모두 `EMPTY_CART`를 반환했다. 채팅이 받는 사용자 헤더가 비면 400, URL의 소유자와 다르면 403이었다. 모델을 호출하는 평가에서는 시작한 셸의 무료 키를 이름으로 전달하고 검색 후보·토큰 수·지연·제한된 실패 유형만 별도의 비공개 측정 파일에 남겼다.

## 상품 목록 준비

[도매 상품 적재기](../cartrecipe/prepare_catalog.py)로 로컬 쇼핑 DB와 Elasticsearch에 상품을 넣은 뒤 이 디렉터리에서 다음 명령을 실행한다.

```bash
python3 seed_catalog.py
```

이 명령은 로컬 검색 색인에 원본 파일 식별자와 행 번호가 등록된 판매 가능 상품을 읽는다. 기본 70건을 `seeded-products.json`에 저장한다. 표본 크기는 `--limit`, 저장 파일은 `--out`으로 지정한다. 스텁은 이 목록의 실제 상품 ID를 사용한다. 카테고리별 품질을 비교할 때는 표본에 필요한 카테고리가 있는지 먼저 확인한다.

## 장바구니 조회를 스텁으로 대체하기

상품 목록에 있는 이름 일부를 쉼표로 구분해 입력한다. 파일을 다른 위치에 저장했다면 `STUB_PRODUCTS`에 경로를 지정한다.

```bash
python3 cart_stub.py 8081 "감자,양파"
```

앱을 실행할 때 쇼핑 서비스 주소를 `SHOPPING_SERVICE_URL=http://127.0.0.1:8081`, 검색 서버 주소를 `ELASTICSEARCH_URIS=http://127.0.0.1:19200`으로 지정한다. 스텁은 시작 시 고른 고정 장바구니를 반환한다. 실제 쇼핑 API 응답과 상품 상세 연결은 로컬 쇼핑 서비스에서 따로 검증한다.
