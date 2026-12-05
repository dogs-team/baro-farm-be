package com.barofarm.ai.recommend.presentation;

import com.barofarm.ai.recommend.application.PersonalizedRecommendService;
import com.barofarm.ai.recommend.application.RecipeRecommendService;
import com.barofarm.ai.recommend.application.SimilarProductRecommendService;
import com.barofarm.ai.recommend.application.dto.RecipeRecommendResponse;
import com.barofarm.ai.recommend.exception.RecommendErrorCode;
import com.barofarm.ai.search.application.dto.product.ProductSummaryResponse;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI 기반 상품 및 레시피 추천 API 엔드포인트를 제공하는 프리젠테이션 컨트롤러입니다.
 *
 * [제공 기능]
 * 1. 개인화 상품 추천: 사용자의 누적 행동(장바구니·주문) 취향 벡터 기반 맞춤 상품 목록 제공 (`/personalized/{userId}`)
 * 2. 장바구니 기반 레시피 추천: 사용자의 장바구니 식재료로 조리 가능한 레시피 및 부족한 재료 구매 연관 상품 제공 (`/recipes/{userId}`)
 * 3. 유사 상품 추천: 특정 상품 상세 페이지에서 해당 상품과 성격이 가장 가까운 대체/연관 상품 목록 제공 (`/similar/{productId}`)
 */
@Tag(name = "추천", description = "개인화 추천 및 레시피 추천 API")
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

    /** 사용자 취향 벡터 기반 개인화 추천 서비스 */
    private final PersonalizedRecommendService personalizedRecommendService;

    /** 장바구니에 맞는 원문 레시피와 부족 재료의 구매 후보를 찾는 서비스 */
    private final RecipeRecommendService recipeRecommendService;

    /** 상품 벡터 기반 유사 상품 추천 서비스 */
    private final SimilarProductRecommendService similarProductRecommendService;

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
     * 특정 사용자의 취향 벡터를 기반으로 개인화된 상품 목록을 조회합니다.
     *
     * @param userId 추천 대상 사용자의 UUID
     * @param topK   추천받을 상품 수 (기본값: 5개)
     * @return 개인화 추천 상품 응답 DTO 목록
     */
    @Operation(
        summary = "개인화 추천 상품 조회",
        description = "사용자의 행동 로그를 기반으로 생성된 프로필 벡터와 상품 벡터의 유사도를 계산하여 개인화된 상품을 추천"
    )
    @GetMapping("/personalized/{userId}")
    public ResponseDto<List<ProductSummaryResponse>> getPersonalizedRecommendations(
        @Parameter(description = "사용자 ID", example = "550e8400-e29b-41d4-a716-446655440000")
        @PathVariable UUID userId,
        @RequestHeader(value = AUTHENTICATED_USER_HEADER, required = false) UUID authenticatedUserId,
        @Parameter(description = "추천할 상품 개수 (1~50)", example = "5")
        @RequestParam(required = false, defaultValue = "5") int topK
    ) {
        verifyOwner(userId, authenticatedUserId);

        List<ProductSummaryResponse> result = personalizedRecommendService.recommendProducts(userId, topK);
        return ResponseDto.ok(result);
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

    /**
     * 특정 상품 상세 페이지에서 해당 상품과 가장 유사한 대체 상품들을 조회합니다.
     *
     * @param productId 기준 상품의 UUID
     * @param topK      추천받을 유사 상품 수 (기본값: 3개)
     * @return 유사 상품 추천 응답 DTO 목록
     */
    @Operation(summary = "특정 상품과 유사한 상품 추천",
        description = "같은 하위 카테고리의 판매 가능 상품을 벡터 유사도순으로 최대 topK개 반환합니다. 후보가 적으면 있는 만큼 반환합니다."
    )
    @GetMapping("/similar/{productId}")
    public ResponseDto<List<ProductSummaryResponse>> getSimilarProducts(
        @Parameter(description = "기준 상품 ID", example = "00a1a1a1-a1a1-1a1a-a1a1-a1a1a1a1a1a1")
        @PathVariable UUID productId,
        @Parameter(description = "요청 개수(1~50). 상세 화면에는 최대 3개를 반환합니다", example = "3")
        @RequestParam(required = false, defaultValue = "3") int topK
    ) {
        // [서비스 위임 및 응답 포장]
        // 기준 상품의 임베딩 벡터를 바탕으로 유사 상품 목록을 조회한 후 표준 ResponseDto로 반환합니다.
        List<ProductSummaryResponse> result =
            similarProductRecommendService.recommendSimilarProducts(productId, topK);
        return ResponseDto.ok(result);
    }

    /**
     * 경로에 적힌 사용자와 게이트웨이가 실어 보낸 사용자가 같은지 확인한다.
     *
     * <p>2026-09-08까지는 확인하지 않았다. 그래서 주소의 사용자 번호만 바꾸면 남의 개인화 추천을 보거나,
     * 남의 장바구니 재료로 만든 레시피를 받아 볼 수 있었다 — 레시피 추천은 이 값을 그대로 장바구니
     * 서비스에 다시 실어 보내기 때문이다.
     *
     * <p>헤더가 <b>없으면 막지 않는다.</b> 게이트웨이가 이 헤더를 실제로 넣어 주는지 아직 확인되지 않아
     * (docs/audits/open-items.md B-2), 지금 헤더를 필수로 만들면 두 API가 통째로 막힐 수 있다.
     * 헤더가 확인되면 그때 없는 경우도 거절하도록 바꾸고 경로 변수를 지우는 것이 최종 모습이다.
     * 그전까지도 "남의 것을 대놓고 요청하는" 경우는 이 검사로 막힌다.
     */
    private void verifyOwner(UUID pathUserId, UUID authenticatedUserId) {
        if (authenticatedUserId != null && !authenticatedUserId.equals(pathUserId)) {
            throw new CustomException(RecommendErrorCode.USER_MISMATCH);
        }
    }
    /** 레시피 조회에는 인증된 사용자 ID가 필요하다. 헤더 누락과 경로의 소유자 불일치를 별도 오류로 반환한다. */
    private void verifyRecipeOwner(UUID userId, UUID authenticatedUserId) {
        if (authenticatedUserId == null) {
            throw new CustomException(RecommendErrorCode.MISSING_CHAT_IDENTITY);
        }
        verifyOwner(userId, authenticatedUserId);
    }
}
