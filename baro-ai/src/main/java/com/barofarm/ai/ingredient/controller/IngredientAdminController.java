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

/** 식재료 사전 관리와 레시피 게시 요청에서 재색인용 관리 토큰을 확인한다. */
@Tag(name = "ingredient-catalog-admin")
@RestController
@RequestMapping("${api.v1}/search/admin/ingredients")
public class IngredientAdminController {
    private final String token;
    private final IngredientAdminService ingredients;
    private final RecipePublishService recipes;

    public IngredientAdminController(@Value("${baro.ai.admin-token:}") String token,
                                     IngredientAdminService ingredients, RecipePublishService recipes) {
        this.token = token;
        this.ingredients = ingredients;
        this.recipes = recipes;
    }

    @PostMapping("/recipes")
    public ResponseDto<String> publish(@RequestHeader("X-Admin-Token") String supplied,
                                             @RequestBody List<JsonNode> docs) {
        authorize(supplied);
        return ResponseDto.ok(recipes.publish(docs));
    }

    @PostMapping("/initialize")
    public ResponseDto<Boolean> initialize(@RequestHeader("X-Admin-Token") String supplied) {
        authorize(supplied);
        ingredients.initialize();
        return ResponseDto.ok(true);
    }

    @PostMapping("/resume")
    public ResponseDto<Boolean> resume(@RequestHeader("X-Admin-Token") String supplied,
                                      @RequestBody Map<String, String> catalog) {
        authorize(supplied);
        ingredients.resume(catalog.get("cluster"));
        return ResponseDto.ok(true);
    }

    @GetMapping("/reviews")
    public ResponseDto<JsonNode> reviews(@RequestHeader("X-Admin-Token") String supplied) {
        authorize(supplied);
        return ResponseDto.ok(ingredients.reviews());
    }

    @PostMapping("/reviews/{id}")
    public ResponseDto<Boolean> review(@RequestHeader("X-Admin-Token") String supplied, @PathVariable String id,
                                      @RequestBody Review review) {
        authorize(supplied);
        ingredients.review(id, review);
        return ResponseDto.ok(true);
    }

    @PostMapping("/withdraw")
    public ResponseDto<Boolean> withdraw(@RequestHeader("X-Admin-Token") String supplied,
                                         @RequestBody List<String> pair) {
        authorize(supplied);
        ingredients.withdraw(pair);
        return ResponseDto.ok(true);
    }

    private void authorize(String supplied) {
        if (token.isBlank() || !token.equals(supplied)) {
            throw new CustomException(SearchErrorCode.ADMIN_TOKEN_INVALID);
        }
    }
}
