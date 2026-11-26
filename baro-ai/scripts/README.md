# 바로팜 AI 로컬 도구

이미 상품과 레시피를 넣어 둔 Docker 환경에서는 쇼핑 앱과 추천 앱을 바로 사용할 수 있다. 브라우저로 응답을 보려면 [응답 확인 화면](http://127.0.0.1:18107/)을 연다. 화면이 실행 중이면 같은 명령을 다시 실행할 필요가 없다.

| 목적 | 폴더 | 시작 파일 |
|---|---|---|
| 원본 적재, 재료명 추출, 레시피 전체 게시 | [data_setup](data_setup/) | [원본 적재와 게시](data_setup/import_source.py) · [재료명 추출](data_setup/normalize_ingredients.py) |
| 도매 상품 적재와 기존 쇼핑 분류 적용 | [data_setup](data_setup/) | [도매 적재](data_setup/prepare_catalog.py) · [고정 매대 대조](data_setup/shopping_taxonomy.py) · [분류 이관](data_setup/migrate_shopping_categories.py) |
| 장바구니와 구매 카드 평가 | [evaluation](evaluation/) | [단일 요청 검토와 평가](evaluation/cart_recipe/README.md) · [이전 평가기](evaluation/evaluate_baskets.py) · [Java 구매 판정 확인](evaluation/PurchaseCardProbe.java) |
| 상품 검색 평가 | [evaluation](evaluation/) | [색인과 원본 대조](evaluation/verify_snapshot.py) · [검색 결과 비교](evaluation/evaluate_hybrid.py) |
| 장바구니 추천 검증 | [평가 모듈](evaluation/cart_recipe/) | [설치와 검증 기준](evaluation/cart_recipe/safeguards.md) |
| 실제 쇼핑 장바구니로 추천 요청 시연 | [local](local/) | [Docker와 로컬 도구 사용법](local/README.md) |

## 레시피를 게시할 때

[원본 적재기](data_setup/import_source.py)의 `publish-recipes`는 지정한 원본 묶음을 읽고 [재료 추출기](data_setup/normalize_ingredients.py)를 호출한다. 예를 들어 ‘감자 2개’에서 검색어 ‘감자’와 근거 문구를 얻는다. 추출기는 [Java 지시문](../src/main/java/com/barofarm/ai/ingredient/prompt/IngredientPrompts.java)을 사용하고, 같은 입력에 대한 검증 결과가 캐시에 있으면 재사용한다.

선택한 출처별로 읽은 건수, 제외 사유와 전달 예정 건수를 추출 전에 표준 오류로 출력한다. 유효한 행이 없는 출처는 경고한다. 다른 출처에 유효한 행이 있으면 기존처럼 전체 교체를 진행하므로 빠진 원문이 있을 수 있다. 지정하지 않은 선택 출처는 검사하지 않는다. 원본 묶음 자체가 없거나 모든 행이 제외되면 기존처럼 중단한다. 게시 결과는 표준 출력에 기존 JSON으로 남긴다.

게시 전에 로컬 관리 주소 `BARO_AI_ADMIN_URL`과 `BARO_AI_ADMIN_TOKEN` 설정을 확인한다. 주소를 생략하면 기존 기본값 `http://127.0.0.1:18098`을 쓴다. 서버 접속이나 토큰 유효성까지 확인하는 절차는 아니다.

- 모든 요청이 캐시에 있으면 모델 호출 없이 게시한다. 이 명령은 실제 게시 명령이므로 별도 승인 후에만 실행한다.
- 캐시에 없는 요청은 중복을 빼고 센다. 유료 추출을 별도로 승인받은 경우에만 `publish-recipes` 인자 끝에 `--max-calls N`으로 해당 실행의 허용 횟수를 지정한다. 한도가 없거나 부족하면 필요한 건수를 표시하고 첫 호출 전에 중단한다. 추출하려면 `OPENAI_API_KEY`도 필요하다.
- 재료표에 같은 표현이 여러 번 나오면 한 위치에서 단어 끝과 가공 형태가 모두 맞아야 한다. ‘감자탕, 감자 전분’의 감자는 제외하고 따로 적힌 감자는 남긴다.

[alias_events.py](data_setup/alias_events.py)는 준비된 전체 목록을 `POST /api/v1/search/admin/ingredients/recipes`로 전송한다. [관리자 컨트롤러](../src/main/java/com/barofarm/ai/ingredient/controller/IngredientAdminController.java)가 관리 토큰을 확인한다. [Java 게시 서비스](../src/main/java/com/barofarm/ai/ingredient/service/RecipePublishService.java)는 새 검색 색인에 목록을 저장하고 건수 검증까지 성공하면 추천 앱이 새 색인을 읽도록 전환한다. 이 과정에서 MySQL 원본은 그대로 남는다.

**전체 게시 API에는 공공 원문 전체를 보낸다.** 한 편만 보내면 기존 목록이 그 한 편으로 교체된다. 사용자 등록은 종료했고 기존 글은 보관한다.

기존 [장바구니 평가](evaluation/evaluate_baskets.py)는 공공데이터 목록을 기준으로 채점한다. 기존 결과를 재현할 때는 사용자 글이 없는 별도 평가 환경을 사용한다. 사용자 글이 후보에 섞이면 평가기가 해당 ID의 원문을 찾지 못한다.

## 상품을 직접 적재할 때

판매자가 상품을 등록하면 [쇼핑 서비스](../../baro-shopping/src/main/java/com/barofarm/shopping/product/application/ProductService.java)가 선택한 `categoryId`로 기존 매대를 확인한다. 도매 상품을 한꺼번에 넣을 때는 [shopping_taxonomy.py](data_setup/shopping_taxonomy.py)가 상품별 분류표를 [고정 매대 목록](../../baro-shopping/src/main/resources/catalog/shopping-shelves.csv)과 대조한다.

앱이 상품 이벤트를 소비할 때는 [Java 변경 기록](../src/main/java/com/barofarm/ai/ingredient/service/ProductAliasChanges.java)을 거친다. 로컬 도구가 Elasticsearch에 직접 쓰면 이 코드를 거치지 않는다. [alias_events.py](data_setup/alias_events.py)는 사전 갱신이 활성화된 경우 성공한 상품 ID를 기록하고 Java 앱에 처리를 요청한다. 삭제 전에는 중단에 대비해 대상도 기록한다. [사전 갱신 서비스](../src/main/java/com/barofarm/ai/ingredient/service/IngredientAliasUpdateService.java)가 실제 이름 묶음을 다시 계산한다.

## 로컬에서 확인하기

저장소 루트에서 아래 명령을 실행한다. 처음 두 명령은 데이터 적재와 평가 도구를 각각 검사한다. 마지막 명령은 실제 쇼핑 앱과 추천 앱에 연결하는 화면을 띄운다.

```bash
python3 -B -m unittest discover -s baro-ai/scripts/data_setup
python3 -B -m unittest discover -s baro-ai/scripts/evaluation
python3 -B baro-ai/scripts/local/response_viewer.py
```

시연 버튼을 누르면 쇼핑 앱에서 [임시 장바구니](local/shopping_cart.py)를 만들어 추천을 요청한 뒤 정리한다. 실제 모델 사용량이 발생할 수 있다.
