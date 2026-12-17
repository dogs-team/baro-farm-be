package com.barofarm.ai.ingredient.controller;

import com.barofarm.ai.ingredient.dto.Review;
import com.barofarm.ai.ingredient.service.IngredientAdminService;
import com.barofarm.ai.ingredient.service.RecipePublishService;
import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.dto.ResponseDto;
import com.barofarm.exception.CustomException;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 식재료 사전 관리와 레시피 게시 요청을 관리 토큰으로 제한한다. */
@Tag(name = "ingredient-catalog-admin")
@RestController
@RequestMapping("${api.v1}/search/admin/ingredients")
public class IngredientAdminController {
    private final String adminToken;
    private final IngredientAdminService ingredients;
    private final RecipePublishService recipes;

    public IngredientAdminController(@Value("${baro.ai.admin-token:}") String adminToken,
                                     IngredientAdminService ingredients, RecipePublishService recipes) {
        this.adminToken = adminToken;
        this.ingredients = ingredients;
        this.recipes = recipes;
    }

    @PostMapping("/recipes")
    public ResponseDto<String> publish(@RequestHeader("X-Admin-Token") String requestToken,
                                       @RequestBody List<JsonNode> recipeDocuments) {
        authorize(requestToken);
        return ResponseDto.ok(recipes.publish(recipeDocuments));
    }

    @PostMapping("/initialize")
    public ResponseDto<Boolean> initialize(@RequestHeader("X-Admin-Token") String requestToken) {
        authorize(requestToken);
        ingredients.initialize();
        return ResponseDto.ok(true);
    }

    @PostMapping("/resume")
    public ResponseDto<Boolean> resume(@RequestHeader("X-Admin-Token") String requestToken,
                                      @RequestBody Map<String, String> catalog) {
        authorize(requestToken);
        ingredients.resume(catalog.get("cluster"));
        return ResponseDto.ok(true);
    }

    @GetMapping("/reviews")
    public ResponseDto<JsonNode> reviews(@RequestHeader("X-Admin-Token") String requestToken) {
        authorize(requestToken);
        return ResponseDto.ok(ingredients.reviews());
    }

    @PostMapping("/reviews/{id}")
    public ResponseDto<Boolean> review(@RequestHeader("X-Admin-Token") String requestToken, @PathVariable String id,
                                      @RequestBody Review review) {
        authorize(requestToken);
        ingredients.review(id, review);
        return ResponseDto.ok(true);
    }

    @PostMapping("/withdraw")
    public ResponseDto<Boolean> withdraw(@RequestHeader("X-Admin-Token") String requestToken,
                                         @RequestBody List<String> pair) {
        authorize(requestToken);
        ingredients.withdraw(pair);
        return ResponseDto.ok(true);
    }

    private void authorize(String requestToken) {
        // 서버 설정과 요청 헤더가 모두 비어 있어도 관리자 권한을 주지 않는다.
        if (adminToken.isBlank() || !adminToken.equals(requestToken)) {
            throw new CustomException(SearchErrorCode.ADMIN_TOKEN_INVALID);
        }
    }
}
