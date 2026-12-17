package com.barofarm.ai.recipe.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.io.IOException;

/** 전체 장바구니에 적용할 한 번의 요리 요청. */
public record RecipeRequest(
    @JsonProperty(required = true) @JsonDeserialize(using = RecipeRequest.QueryDeserializer.class) String query
) {
    public static final class QueryDeserializer extends JsonDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(String.class, "query는 문자열이어야 합니다.");
            }
            return parser.getText();
        }
    }

    /** 선택한 상품만 추천에 쓰려는 요청을 전체 장바구니 요청으로 잘못 처리하지 않도록 query 외의 필드는 거절한다. */
    @JsonAnySetter
    public void rejectUnknownField(String name, Object value) {
        throw new IllegalArgumentException("지원하지 않는 추천 요청 필드입니다.");
    }
}
