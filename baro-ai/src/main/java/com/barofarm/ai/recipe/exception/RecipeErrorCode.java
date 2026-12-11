package com.barofarm.ai.recipe.exception;

import com.barofarm.exception.BaseErrorCode;
import lombok.AllArgsConstructor;
import lombok.Getter;
import org.springframework.http.HttpStatus;

@Getter
@AllArgsConstructor
public enum RecipeErrorCode implements BaseErrorCode {

    INGREDIENT_EXTRACTION_FAILED(HttpStatus.BAD_GATEWAY, "레시피 원문에서 재료를 확인하지 못했습니다."),
    /** 후속 질문에 발화 목록이 없거나 빈 발화가 포함된 경우. */
    EMPTY_CHAT_MESSAGE(HttpStatus.BAD_REQUEST, "현재 대화의 사용자 발화를 입력해 주세요."),
    /** 장바구니 레시피를 요청하면서 인증된 사용자 ID가 전달되지 않은 경우. */
    MISSING_CHAT_IDENTITY(HttpStatus.BAD_REQUEST, "인증된 사용자 헤더가 필요합니다."),

    /**
     * 게이트웨이가 실어 보낸 사용자와 경로에 적힌 사용자가 다른 경우.
     *
     * 2026-09-08까지 이 API들은 경로에 적힌 `{userId}`를 그대로 믿었고, 그 값으로 장바구니 서비스까지
     * 조회했다. 주소창의 숫자만 바꾸면 남의 장바구니 재료로 만든 레시피를 볼 수 있었다는 뜻이다.
     * 이제 게이트웨이가 넣어 주는 `X-User-Id` 헤더가 있으면 그쪽을 신원으로 보고, 경로와 다르면 막는다.
     */
    USER_MISMATCH(HttpStatus.FORBIDDEN, "다른 사용자의 정보는 조회할 수 없습니다.");

    /** HTTP 응답 상태 코드 */
    private final HttpStatus status;

    /** 사용자에게 반환할 상세 에러 메시지 */
    private final String message;
}
