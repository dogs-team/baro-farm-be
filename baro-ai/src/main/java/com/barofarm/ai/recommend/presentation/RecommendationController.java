package com.barofarm.ai.recommend.presentation;

import com.barofarm.ai.recommend.application.RecipeRecommendService;
import com.barofarm.ai.recommend.application.dto.RecipeRecommendResponse;
import com.barofarm.ai.recommend.exception.RecommendErrorCode;
import com.barofarm.dto.ResponseDto;
import com.barofarm.exception.CustomException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "추천", description = "장바구니 레시피 추천 API")
@RestController
@RequestMapping("${api.v1}/recommendations")
@RequiredArgsConstructor
public class RecommendationController {

    /**
     * 후속 질문에서 클라이언트가 전달하는 대화 문맥.
     *
     * @param messages 오래된 것부터 나열한 사용자 발화. 마지막 항목이 이번 질문이다.
     * @param currentRecipeId 직전에 화면에 표시한 원문 ID
     */
    public record ChatRequest(List<String> messages, String currentRecipeId) { }

    /**
     * 게이트웨이가 토큰을 검증한 뒤 넣어 주는 사용자 식별자 헤더.
     *
     * baro-ai는 토큰을 직접 검증하지 않으므로 이 헤더가 이 모듈이 아는 유일한 신원이다.
     */
    private static final String AUTHENTICATED_USER_HEADER = "X-User-Id";

    /** 장바구니에 맞는 원문 레시피와 부족 재료의 구매 후보를 찾는 서비스 */
    private final RecipeRecommendService recipeRecommendService;

    /**
     * 본인 장바구니와 현재 대화의 발화로 후속 질문을 처리한다.
     *
     * @return 첫 추천과 같은 형식의 원문·근거 또는 응답을 만들지 못한 사유
     */
    @Operation(summary = "장바구니 레시피 후속 질문",
        description = "현재 대화의 사용자 발화와 최신 장바구니로 원문 레시피를 확인한다.")
    @PostMapping("/recipes/{userId}/chat")
    public ResponseDto<RecipeRecommendResponse> chat(
        @PathVariable UUID userId,
        @Parameter(required = true) @RequestHeader(value = AUTHENTICATED_USER_HEADER, required = false)
        UUID authenticatedUserId,
        @RequestBody ChatRequest request
    ) {
        verifyRecipeOwner(userId, authenticatedUserId);
        if (request.messages() == null || request.messages().isEmpty()
            || request.messages().stream().anyMatch(m -> m == null || m.isBlank())) {
            throw new CustomException(RecommendErrorCode.EMPTY_CHAT_MESSAGE);
        }
        return ResponseDto.ok(recipeRecommendService.recommend(userId, request.messages(), request.currentRecipeId()));
    }

    /**
     * 사용자의 현재 장바구니 품목을 분석하여 최적의 요리 레시피와 부족한 재료 상품을 조회합니다.
     *
     * @param userId 장바구니를 조회할 사용자의 UUID
     * @return 레시피 정보 및 부족한 재료 구매 추천 DTO
     */
    @Operation(
        summary = "사용자의 장바구니 기반 레시피 추천",
        description = "장바구니 재료를 쓰는 원문 한 편과 출처·조리 단계·확인된 구매 상품을 제공"
    )
    @GetMapping("/recipes/{userId}")
    public ResponseDto<RecipeRecommendResponse> recommendFromCartWithMissing(
        @Parameter(description = "사용자 ID", example = "550e8400-e29b-41d4-a716-446655440000")
        @PathVariable UUID userId,
        @Parameter(required = true) @RequestHeader(value = AUTHENTICATED_USER_HEADER, required = false)
        UUID authenticatedUserId
    ) {
        verifyRecipeOwner(userId, authenticatedUserId);

        RecipeRecommendResponse result = recipeRecommendService.recommendFromCartWithMissing(userId);
        return ResponseDto.ok(result);
    }

    /** 레시피 조회에는 인증된 사용자 ID가 필요하다. 헤더 누락과 경로의 소유자 불일치를 별도 오류로 반환한다. */
    private void verifyRecipeOwner(UUID userId, UUID authenticatedUserId) {
        if (authenticatedUserId == null) {
            throw new CustomException(RecommendErrorCode.MISSING_CHAT_IDENTITY);
        }
        if (!authenticatedUserId.equals(userId)) {
            throw new CustomException(RecommendErrorCode.USER_MISMATCH);
        }
    }
}
