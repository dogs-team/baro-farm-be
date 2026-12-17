package com.barofarm.ai.search.document;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.Getter;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.TypeAlias;
import org.springframework.data.elasticsearch.annotations.DateFormat;
import org.springframework.data.elasticsearch.annotations.Document;
import org.springframework.data.elasticsearch.annotations.Field;
import org.springframework.data.elasticsearch.annotations.FieldType;
import org.springframework.data.elasticsearch.annotations.InnerField;
import org.springframework.data.elasticsearch.annotations.MultiField;
import org.springframework.data.elasticsearch.annotations.Setting;

/** 상품 검색과 자동완성, 레시피에 필요한 재료별 상품 조회에 공통으로 쓰는 Elasticsearch 문서다. */
@Getter
@TypeAlias("com.barofarm.ai.search.domain.ProductDocument")
@Document(indexName = "product")
@Setting(settingPath = "settings/autocomplete-analyzer.json")
public class ProductDocument {

    /** 검색과 자동완성에서 같은 판매 상태의 상품만 노출한다. */
    public static final List<String> PURCHASABLE_STATUSES = List.of("ON_SALE", "DISCOUNTED");

    @Id
    @Field(type = FieldType.Keyword)
    private UUID productId;

    /** 상품명을 한국어 단어로 나눠 검색한다. 오타가 있는 검색어는 {@code word}, 자동완성은 {@code ac}와 비교한다. */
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

    @Field(type = FieldType.Keyword)
    private UUID productCategoryId;

    /** 검색 요청에서 지정한 카테고리 코드와 비교한다. */
    @Field(type = FieldType.Keyword)
    private String productCategoryCode;

    @Field(type = FieldType.Keyword)
    private String productCategoryName;

    @Field(type = FieldType.Keyword)
    private List<String> productCategoryPathCodes;

    @Field(type = FieldType.Keyword)
    private String productShelfCode;

    /** 레시피의 재료명과 대조할 검색용 이름이다. 재료를 확인하지 못한 상품은 비워 둔다. */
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

    /** 가격 범위 검색에 쓰는 판매가(원). */
    @Field(type = FieldType.Long)
    private Long price;

    @Field(type = FieldType.Keyword)
    private String status;

    /** 검색 결과가 동점일 때 최신순으로 정렬할 시각. 경로별 기준은 ProductIndexRequest를 따른다. */
    @Field(type = FieldType.Date, format = {DateFormat.date_time, DateFormat.date_time_no_millis})
    private Instant updatedAt;

    /** 상품 설명은 저장하지만 상품명을 검색할 때는 사용하지 않는다. */
    @Field(type = FieldType.Text, index = false)
    private String description;

    /** 도매 자료 파일의 해시. 같은 원본에서 수집한 상품을 식별한다. */
    @Field(type = FieldType.Keyword)
    private String sourceHash;

    /** 도매 원본 안의 행 번호. sourceHash와 함께 원래 상품 행을 찾는 데 쓴다. */
    @Field(type = FieldType.Integer)
    private Integer sourceRow;

    /** 검색어와 상품의 의미를 비교할 때 쓰는 벡터다. 상품을 갱신할 때 새로 만들지 않고 기존 값을 유지한다. */
    @Field(type = FieldType.Dense_Vector, dims = 768)
    private float[] vector;

    @Field(type = FieldType.Object, enabled = false)
    private IngredientNormalization ingredientNormalization;

    /** 재료를 확인한 판매명 구절과 가공 방식(전분, 통조림 등)을 재료명과 함께 보관한다. */
    public record IngredientNormalization(String version, String key, String evidence, String form) {
        public static final String VERSION = "product-ko-v3";
    }

    /** 판매명이 같으면 기존 도매 자료에서 가져온 상품의 출처를 유지한다. */
    public void retainSourceFrom(ProductDocument previous) {
        if (previous == null || !Objects.equals(productName, previous.productName)) {
            return;
        }
        sourceHash = previous.sourceHash;
        sourceRow = previous.sourceRow;

        // 재료명을 추출할 때 카테고리도 참고하므로 분류가 바뀌면 이전 재료명을 쓰지 않는다.
        boolean sameCategory = Objects.equals(productCategoryCode, previous.productCategoryCode)
            && Objects.equals(productCategoryName, previous.productCategoryName);
        var previousExtraction = previous.ingredientNormalization;
        if (sameCategory && previousExtraction != null
            && IngredientNormalization.VERSION.equals(previousExtraction.version())) {
            ingredientNormalization = previousExtraction;
            normalizedIngredientName = previous.normalizedIngredientName;
        }
    }

    /** 판매 중인 상품도 이름이나 가격 등 구매에 필요한 정보가 빠져 있으면 제외한다. */
    public boolean isPurchasable() {
        return productId != null && productName != null && !productName.isBlank()
            && price != null && price >= 0 && status != null && PURCHASABLE_STATUSES.contains(status);
    }

    /** Elasticsearch가 저장된 필드로 상품을 복원할 때 쓰는 기본 생성자. */
    public ProductDocument() {
    }

    /** 이벤트 또는 재색인 요청에서 읽은 판매 정보와 기존 벡터로 색인 문서를 만든다. */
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
