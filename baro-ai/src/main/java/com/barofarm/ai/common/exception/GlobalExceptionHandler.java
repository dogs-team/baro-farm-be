package com.barofarm.ai.common.exception;

import com.barofarm.exception.BaseExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** baro-ai 컨트롤러에서 발생한 예외에 baro-common의 공통 HTTP 오류 응답 규칙을 적용한다. */
@RestControllerAdvice
public class GlobalExceptionHandler extends BaseExceptionHandler {
}
