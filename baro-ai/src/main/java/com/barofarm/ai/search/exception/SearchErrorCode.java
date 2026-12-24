package com.barofarm.ai.search.exception;

import com.barofarm.exception.BaseErrorCode;
import lombok.AllArgsConstructor;
import lombok.Getter;
import org.springframework.http.HttpStatus;

/** 상품 검색과 재색인, 재료 별칭 검토 요청을 거절할 때의 HTTP 상태와 응답 메시지를 정의한다. */
@Getter
@AllArgsConstructor
public enum SearchErrorCode implements BaseErrorCode {

    INVALID_PAGE(HttpStatus.BAD_REQUEST, "페이지 번호는 0 이상이어야 합니다."),

    INVALID_PAGE_SIZE(HttpStatus.BAD_REQUEST, "페이지 크기는 1 이상 100 이하여야 합니다."),

    /** 이전 페이지에서 건너뛴 상품까지 합쳐 10,000건을 넘는 요청은 Elasticsearch에 전달하지 않는다. */
    PAGE_RANGE_EXCEEDED(HttpStatus.BAD_REQUEST, "조회 가능한 범위를 넘었습니다. 검색 조건을 좁혀 주세요."),

    INVALID_AUTOCOMPLETE_SIZE(HttpStatus.BAD_REQUEST, "자동완성 개수는 1 이상 20 이하여야 합니다."),

    REINDEX_ALREADY_RUNNING(HttpStatus.CONFLICT, "재색인이 이미 진행 중입니다. 끝난 뒤 다시 요청해 주세요."),

    INGREDIENT_REVIEW_CONFLICT(HttpStatus.CONFLICT, "검토 근거가 바뀌었거나 이미 결정한 이름 쌍입니다."),

    INGREDIENT_WITHDRAWAL_UNCONFIRMED(HttpStatus.SERVICE_UNAVAILABLE, "재료 별칭 철회 요청의 저장 여부를 확인할 수 없습니다."),

    /** 관리 API 토큰이 없거나 서버에 설정된 값과 다른 경우 */
    ADMIN_TOKEN_INVALID(HttpStatus.FORBIDDEN, "관리 작업을 수행할 권한이 없습니다.");

    private final HttpStatus status;

    private final String message;
}
