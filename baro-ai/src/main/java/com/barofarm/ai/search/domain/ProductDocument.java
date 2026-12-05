package com.barofarm.ai.search.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import lombok.Getter;
import org.springframework.data.annotation.Id;
import org.springframework.data.elasticsearch.annotations.DateFormat;
import org.springframework.data.elasticsearch.annotations.Document;
import org.springframework.data.elasticsearch.annotations.Field;
import org.springframework.data.elasticsearch.annotations.FieldType;
import org.springframework.data.elasticsearch.annotations.InnerField;
import org.springframework.data.elasticsearch.annotations.MultiField;
import org.springframework.data.elasticsearch.annotations.Setting;

/**
 * Elasticsearch 상품 검색 문서입니다. 상품명 OpenAI 벡터를 product 인덱스에서 읽고 씁니다.
 *
 * [인덱스 매핑 및 검색 필드 구성]
 * - productId: 상품 고유 식별자 (문서 ID)
 * - productName: Nori 형태소 분석(기본 검색) 및 Standard 분석(오탈자 단어 매칭용 subfield) 다중 필드 적용
 * - productCategoryId / Code / Name: 상품 카테고리 필터링 및 응답 노출용 키워드 필드
 * - price: 가격 범위 검색 및 정렬용 Long 필드
 * - status: 현재 판매 상태 (ON_SALE, DISCOUNTED 상태만 검색 및 추천에 노출)
 * - updatedAt: 최신순 정렬(2순위)에 쓰는 시각. 이벤트는 발행 시각, 재색인은 쇼핑의 상품 수정 시각을 받는다
 * - description: 쇼핑 서비스에서 읽은 판매자 설명. 텍스트 검색 대상으로 색인하지 않는다.
 * - vector: 활성 프로필의 임베딩 모델로 생성된 768차원 dense_vector (`script_score` 코사인 유사도 검색용)
 */
@Getter
@Document(indexName = "product")
@Setting(settingPath = "settings/autocomplete-analyzer.json")
public class ProductDocument {

    /**
     * 검색·추천·자동완성이 결과에 내보내는 판매 상태. 지금 실제로 살 수 있는 상품만 고른다는 뜻이다.
     *
     * 키워드 검색·벡터 유사도 후보 조회·자동완성 세 경로가 **모두 이 상수 하나를** 읽는다.
     * 2026-09-08 이전에는 자동완성만 별도 인덱스의 `@Query` 문자열에 상태를 따로 적어 두어
     * 한쪽만 고치면 어긋났는데, 자동완성을 이 문서의 `productName.ac` 서브필드로 옮기면서 해소됐다.
     */
    public static final List<String> PURCHASABLE_STATUSES = List.of("ON_SALE", "DISCOUNTED");

    /** 상품 고유 식별자 (Elasticsearch 문서의 @Id) */
    /** 상품별 쇼핑 분류표의 식품 중분류. 카테고리를 확인하지 못한 상품은 레시피 판단에서 보류한다. */
    public static final Set<String> RECIPE_FOOD_CATEGORIES = Set.of(
        "감자·고구마", "건어물·과메기", "건채소·건나물", "고구마 간식", "고추·피망·파프리카", "고춧가루", "곶감·건과일", "과일청",
        "구운란·가공란", "국·탕", "귤·만감류", "김·미역·다시마", "깨·견과", "나물", "냉동과일", "단감·홍시", "달걀·기타 알", "닭고기",
        "당근·무·뿌리채소", "대추·매실·기타 과일", "돼지고기", "딸기·베리류", "배추·양배추·브로콜리", "버섯", "복숭아·자두·살구", "사과·배",
        "상추·깻잎·샐러드채소", "새우·게", "생선", "소고기", "소금", "수박·참외·멜론", "시금치·부추·잎채소", "쌀·현미·찹쌀", "액젓",
        "양념육·가공육", "양파·마늘·파·생강", "오렌지·레몬·자몽", "오리고기", "오이·가지·호박", "오징어·주꾸미", "옥수수·아스파라거스",
        "인삼·수삼", "잡곡", "절임배추", "젓갈", "조개·전복·기타 해산물", "조림·밑반찬", "콩·팥", "키위·열대과일", "토마토·방울토마토",
        "포도", "혼합과일");

    @Id
    @Field(type = FieldType.Keyword)
    private UUID productId;

    /**
     * 상품명 다중 필드 (MultiField). 한 필드를 세 가지 방식으로 색인한다.
     * - mainField: 한국어 Nori 형태소 분석기 — 한글 검색어 형태소 일치(`match`, `match_phrase`)에 쓴다
     * - word: Standard 분석기로 띄어쓰기 단위 토큰화 — 오탈자 보정(`fuzzy`) 시 단어별 1글자 교정에 쓴다
     * - ac: Edge N-gram 분석기 — 자동완성 접두어 검색에 쓴다. 색인 시 "토마토"가 ["토","토마","토마토"]로
     *   쪼개지고, 조회는 standard로 입력어를 그대로 맞춘다
     *
     * <p>`ac`는 2026-09-08에 여기로 들어왔다. 그전에는 `product-autocomplete`라는 **별도 인덱스**가
     * 상품명·상태를 복제해 갖고 있었다. 그 구조에는 두 가지 문제가 있었다.
     * 첫째, 색인·삭제가 두 인덱스에 나눠 일어나는데 Elasticsearch에는 트랜잭션이 없어 한쪽만 성공할 수
     * 있었다 — 자동완성에는 뜨는데 검색에는 없는 상품이 남을 수 있었다는 뜻이다.
     * 둘째, {@link #PURCHASABLE_STATUSES}를 자동완성 레포지토리가 쓸 수 없어(`@Query` 문자열이라
     * 상수를 끼워 넣지 못한다) 상태 목록이 두 곳에 따로 적혀 있었다.
     * 한 인덱스의 서브필드로 옮기면 두 문제가 함께 사라진다.
     */
    @MultiField(
        mainField = @Field(type = FieldType.Text, analyzer = "nori"),
        otherFields = {
            @InnerField(
                suffix = "word",
                type = FieldType.Text,
                analyzer = "standard"
            ),
            @InnerField(
                suffix = "ac",
                type = FieldType.Text,
                analyzer = "autocomplete_analyzer",
                searchAnalyzer = "standard"
            )
        }
    )
    private String productName;

    /** 상품 카테고리 UUID */
    @Field(type = FieldType.Keyword)
    private UUID productCategoryId;

    /** 상품 카테고리 코드. 검색의 카테고리 필터에 쓴다 */
    @Field(type = FieldType.Keyword)
    private String productCategoryCode;

    /** 상품 카테고리 한글 표시명 */
    @Field(type = FieldType.Keyword)
    private String productCategoryName;

    @Field(type = FieldType.Keyword)
    private List<String> productCategoryPathCodes;

    @Field(type = FieldType.Keyword)
    private String productShelfCode;

    @Field(type = FieldType.Keyword)
    private String normalizedIngredientName;

    /** 쇼핑이 판매자의 매대 선택을 확인했는지 표시한다. */
    @Field(type = FieldType.Boolean)
    private Boolean categoryResolved;

    public void assignShoppingCategory(List<String> path, String shelf, Boolean resolved) {
        productCategoryPathCodes = path;
        productShelfCode = shelf;
        categoryResolved = resolved;
    }

    /** 상품 판매 가격 (가격 범위 필터 및 가격순 정렬에 사용) */
    @Field(type = FieldType.Long)
    private Long price;

    /** 상품 판매 상태 (ON_SALE, DISCOUNTED, SOLD_OUT 등) */
    @Field(type = FieldType.Keyword)
    private String status;

    /** 검색 결과가 동점일 때 최신순으로 정렬할 시각. 경로별 기준은 ProductIndexRequest를 따른다. */
    @Field(type = FieldType.Date, format = {DateFormat.date_time, DateFormat.date_time_no_millis})
    private Instant updatedAt;

    /** 쇼핑 서비스에서 제공한 판매자 설명. */
    @Field(type = FieldType.Text, index = false)
    private String description;

    /** 도매 자료 파일의 해시. 같은 원본에서 수집한 상품을 식별한다. */
    @Field(type = FieldType.Keyword)
    private String sourceHash;

    /** 도매 원본 안의 행 번호. sourceHash와 함께 원래 상품 행을 찾는 데 쓴다. */
    @Field(type = FieldType.Integer)
    private Integer sourceRow;

    /** 활성 프로필의 모델이 생성한 768차원 상품 벡터. 유사 상품·개인화 추천의 코사인 유사도 계산에 쓴다. */
    @Field(type = FieldType.Dense_Vector, dims = 768)
    private float[] vector;

    @Field(type = FieldType.Object, enabled = false)
    private IngredientNormalization ingredientNormalization;

    public record IngredientNormalization(String version, String key, String evidence, String form) {
        public static final String VERSION = "product-ko-v3";
    }

    /** 판매명과 카테고리 코드·이름이 같으면 수집 출처와 현재 버전의 재료 판정을 보존한다. */
    public void retainSourceFrom(ProductDocument previous) {
        if (previous == null) {
            return;
        }
        if (Objects.equals(productName, previous.productName)) {
            sourceHash = previous.sourceHash;
            sourceRow = previous.sourceRow;
        }
        if (Objects.equals(productName, previous.productName)
            && Objects.equals(productCategoryCode, previous.productCategoryCode)
            && Objects.equals(productCategoryName, previous.productCategoryName)
            && previous.ingredientNormalization != null
            && IngredientNormalization.VERSION.equals(previous.ingredientNormalization.version())) {
            ingredientNormalization = previous.ingredientNormalization;
            normalizedIngredientName = previous.normalizedIngredientName;
        }
    }

    /** 실제 판매 식품으로 확인한 문서만 장바구니 해석 및 구매 후보 확인에 보낸다. */
    public boolean isPurchasableFood() {
        return productId != null && productName != null && !productName.isBlank()
            && price != null && price >= 0 && status != null && PURCHASABLE_STATUSES.contains(status)
            && productCategoryName != null && RECIPE_FOOD_CATEGORIES.contains(productCategoryName);
    }

    /** Elasticsearch가 저장된 필드로 상품을 복원할 때 쓰는 기본 생성자. */
    public ProductDocument() {
    }

    /** 이벤트 또는 재색인 요청에서 읽은 판매 정보와 상품명 벡터로 새 색인 문서를 만든다. */
    @SuppressWarnings("checkstyle:ParameterNumber")
    public ProductDocument(
        UUID productId,
        String productName,
        UUID productCategoryId,
        String productCategoryCode,
        String productCategoryName,
        Long price,
        String status,
        Instant updatedAt,
        String description,
        float[] vector) {
        this.productId = productId;
        this.productName = productName;
        this.productCategoryId = productCategoryId;
        this.productCategoryCode = productCategoryCode;
        this.productCategoryName = productCategoryName;
        this.price = price;
        this.status = status;
        this.updatedAt = updatedAt;
        this.description = description;
        this.vector = vector;
    }
}
