package com.barofarm.ai.search.controller;

import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.ai.search.service.ProductReindexService;
import com.barofarm.ai.search.service.ProductReindexService.ReindexPageResult;
import com.barofarm.dto.ResponseDto;
import com.barofarm.exception.CustomException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 관리자가 쇼핑 서비스의 상품 목록을 다시 색인할 때 쓰는 API다. 재료명 추출 비용이 들 수 있어 관리 토큰을 확인한다. */
@Tag(name = "검색 관리", description = "상품 재색인 등 운영 작업")
@RestController
@RequestMapping("${api.v1}/search/admin")
@RequiredArgsConstructor
public class ProductReindexController {

    /** 관리 작업을 허용할 토큰. 비어 있으면 이 경로를 쓸 수 없다 */
    @Value("${baro.ai.admin-token:}")
    private String adminToken;

    private final ProductReindexService productReindexService;

    /** 한 번에 한 페이지만 처리한다. 전체를 다시 색인하려면 {@code hasNext}가 참인 동안 다음 페이지를 요청한다. */
    @Operation(summary = "상품 재색인 (한 페이지)")
    @PostMapping("/reindex")
    public ResponseDto<ReindexPageResult> reindex(
        @RequestHeader(value = "X-Admin-Token", required = false) String token,
        @Parameter(description = "0부터 시작하는 페이지 번호", example = "0")
        @RequestParam(defaultValue = "0") int page,
        @Parameter(description = "이 페이지에서 읽을 상품 수 (1~100)", example = "20")
        @RequestParam(defaultValue = "20") int size
    ) {
        verifyAdminToken(token);
        return ResponseDto.ok(productReindexService.reindexPage(page, size));
    }

    private void verifyAdminToken(String token) {
        if (adminToken == null || adminToken.isBlank() || !adminToken.equals(token)) {
            throw new CustomException(SearchErrorCode.ADMIN_TOKEN_INVALID);
        }
    }
}
