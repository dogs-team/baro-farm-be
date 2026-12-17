package com.barofarm.ai.recipe.exception;

import com.barofarm.exception.BaseErrorCode;
import lombok.AllArgsConstructor;
import lombok.Getter;
import org.springframework.http.HttpStatus;

/** 레시피 추천 요청을 처리하기 전에 거절해야 하는 사유와 HTTP 상태를 정의한다. */
@Getter
@AllArgsConstructor
public enum RecipeErrorCode implements BaseErrorCode {

    INVALID_QUERY(HttpStatus.BAD_REQUEST, "원하는 요리를 입력해 주세요."),
    MISSING_IDENTITY(HttpStatus.BAD_REQUEST, "인증된 사용자 헤더가 필요합니다."),

    /** 경로의 사용자 ID만 믿고 타인의 장바구니를 조회하지 않도록 쇼핑 호출 전에 거절한다. */
    USER_MISMATCH(HttpStatus.FORBIDDEN, "다른 사용자의 정보는 조회할 수 없습니다.");

    private final HttpStatus status;

    private final String message;
}
