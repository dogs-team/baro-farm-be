package com.barofarm.ai.recipe.controller;

import com.barofarm.ai.recipe.dto.RecipeRecommendResponse;
import com.barofarm.ai.recipe.dto.RecipeRequest;
import com.barofarm.ai.recipe.exception.RecipeErrorCode;
import com.barofarm.ai.recipe.service.RecipeRecommendService;
import com.barofarm.dto.ResponseDto;
import com.barofarm.exception.CustomException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 로그인한 사용자의 장바구니를 기준으로 요리 한 편을 추천한다. */
@Tag(name = "추천", description = "장바구니 레시피 추천 API")
@RestController
@RequestMapping("${api.v1}/recommendations")
@RequiredArgsConstructor
public class RecipeController {

    /** 게이트웨이가 인증한 사용자 ID다. 요청 경로의 ID만으로는 소유자를 확인할 수 없다. */
    private static final String AUTHENTICATED_USER_HEADER = "X-User-Id";

    private final RecipeRecommendService recipeRecommendService;

    /** 추천할 요리가 없는 경우에도 HTTP 200을 반환한다. 응답의 reason으로 사유를 구분한다. */
    @Operation(summary = "전체 장바구니와 필수 요리 요청으로 한 편 추천")
    @PostMapping("/recipes/{userId}")
    public ResponseDto<RecipeRecommendResponse> recommend(
        @PathVariable UUID userId,
        @Parameter(required = true) @RequestHeader(value = AUTHENTICATED_USER_HEADER, required = false)
        UUID authenticatedUserId,
        @RequestBody RecipeRequest request
    ) {
        verifyRecipeOwner(userId, authenticatedUserId);
        if (request.query() == null || request.query().isBlank()) {
            throw new CustomException(RecipeErrorCode.INVALID_QUERY);
        }
        return ResponseDto.ok(recipeRecommendService.recommend(userId, request));
    }

    /** 헤더 누락과 다른 사용자의 장바구니 접근을 구분해 각각 다른 오류로 응답한다. */
    private void verifyRecipeOwner(UUID userId, UUID authenticatedUserId) {
        if (authenticatedUserId == null) {
            throw new CustomException(RecipeErrorCode.MISSING_IDENTITY);
        }
        if (!authenticatedUserId.equals(userId)) {
            throw new CustomException(RecipeErrorCode.USER_MISMATCH);
        }
    }
}
