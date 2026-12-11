package com.barofarm.ai.recipe.controller;

import com.barofarm.ai.recipe.dto.RecipeCreateRequest;
import com.barofarm.ai.recipe.dto.RecipeCreateResponse;
import com.barofarm.ai.recipe.service.RecipeRegistrationService;
import com.barofarm.dto.ResponseDto;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "레시피")
@RestController
@RequestMapping("${api.v1}/recipes")
@RequiredArgsConstructor
public class RecipeRegistrationController {
    private final RecipeRegistrationService registration;

    @Operation(summary = "공개 레시피 한 건 등록", description = "다른 사용자도 추천받을 수 있고 공용 재료 사전에 근거를 제공한다.")
    @ApiResponse(responseCode = "201", description = "등록한 글의 ID와 검색용 재료명", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "사용자 식별자 또는 레시피 입력 오류")
    @ApiResponse(responseCode = "502", description = "재료 추출 또는 원문 검증 실패")
    @ApiResponse(responseCode = "500", description = "레시피 저장 실패")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ResponseDto<RecipeCreateResponse> create(
        @Parameter(required = true) @RequestHeader(value = "X-User-Id", required = false) UUID userId,
        @RequestBody RecipeCreateRequest request
    ) {
        if (userId == null) {
            throw new IllegalArgumentException("인증된 사용자 헤더가 필요합니다.");
        }
        return new ResponseDto<>(HttpStatus.CREATED, registration.create(userId, request), null);
    }
}
