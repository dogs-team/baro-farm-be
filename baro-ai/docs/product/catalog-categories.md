# 상품을 등록할 쇼핑 매대

바로팜은 **10개 대분류 아래 고정된 54개 매대**에 식품을 진열한다. 상품을 등록할 때 해당 상품을 판매할 매대를 하나 선택한다. 전체 이름과 소속은 쇼핑 모듈의 CSV가 기준이다. [고정 매대 목록](../../../baro-shopping/src/main/resources/catalog/shopping-shelves.csv) · [상품 ID별 분류표](../../data/recommendations/product-shopping-categories.csv)

| 예시 상품 | 쇼핑에서 찾을 위치 | 레시피 검색에 쓰는 값의 예 |
|---|---|---|
| 수미감자 1kg / 밤고구마 | 채소·버섯 → 감자·고구마 | 같은 매대여도 각각 감자 / 고구마 |
| 손질 꽁치 3마리 / 국산 고등어 1손 | 수산물 → 생선 | 각각 꽁치 / 고등어 |
| 감자깡 / 딸기맛 과자 | 간식·간편식 → 과자·스낵 | 조리용 단일 재료를 확인하기 어려워 생감자·딸기 구매 대상에서 제외 |
| 토마토케첩 / 옥수수전분 | 양념·조미료 → 장류·소스 / 가루·전분 | 각각 토마토케첩 / 옥수수전분 |
| 다진 마늘 | 채소·버섯 → 양파·마늘·파·생강 | 마늘. 판매명에는 ‘다진’ 표기가 남는다. |

위 표는 분류와 재료명을 이해하기 위한 예시다. 상품별 실제 배정은 분류표를 조회한다. 쇼핑 매대는 상품 등록·탐색과 상세·개인화 추천에 쓰인다. AI는 판매명과 매대를 읽고 **그 상품**에서 조리에 쓸 수 있는 재료명을 추출한다. 하나의 매대에 대표 재료를 지정하지 않는다. [추천 흐름](../features/cart-recipe.md) · [상품별 재료명 계약](../specs/cart-recipe/product-ingredient-search.md)

## 매대의 경계

고객이 무엇을 사러 왔는지와 실제 취급할 구색을 기준으로 매대를 정했다. 감자·고구마를 함께 둘러보는 매대와 스낵을 구별하는 예는 이마트몰과 롯데마트에서도 확인할 수 있다. 여러 품목을 한 화면에서 탐색하게 한 B마트의 운영 사례, 상품명과 등록 카테고리·속성을 구분하는 네이버쇼핑의 등록 계약도 참고했다. 각 서비스의 전체 분류 깊이를 그대로 옮기지 않고 바로팜에서 관리할 두 단계로 정했다. [이마트몰 스낵·과자](https://emart.ssg.com/disp/theme/category.ssg?dispCtgId=6000224109) · [롯데마트 고구마·감자](https://lottemartzetta.com/products?sublocationId=e4aee9ca-1aad-4a33-b40d-61b0368f1557) · [B마트 테마관 개선기](https://techblog.woowahan.com/18719/) · [네이버 분류별 속성](https://apicenter.commerce.naver.com/docs/commerce-api/current/get-attribute-list-product)

종·품종·맛·중량을 추가해도 매대 목록은 고정한다. 신규 상품 판매명은 그대로 보존하며, 매대를 분할하거나 이름을 바꾸려면 목록 변경에 관한 별도 승인이 필요하다.

## 로컬 데이터

상품별 분류 CSV에 판매 대상 21,257건과 수집 자료의 판매 제외 사유 413건이 있다. ‘판매 제외’는 상품으로 등록할 수 있는 대분류가 아니다. ‘스테비아 토마토 포장비’처럼 청구 비용만 나타내는 행은 카탈로그에 올리지 않는다. 생식용 상품에 포장 안내가 포함된 경우에는 실제 판매 식품으로 분류한다. [도매 수집 원본](../../data/recommendations/wholesale-products.csv) · [로컬 적재기](../../scripts/cartrecipe/prepare_catalog.py)

상품 시드를 ES에 직접 적재하면 쇼핑 이벤트를 거치지 않는다. 이때 로컬 AI의 `POST /api/v1/search/admin/reindex?page=0&size=100`을 관리자 토큰으로 호출하고 `hasNext`가 참인 동안 다음 페이지를 처리한다. 재색인은 상품명·매대·버전이 같은 추출 결과를 재사용한다. [상품 재색인 API](../../src/main/java/com/barofarm/ai/search/presentation/ProductReindexController.java)
