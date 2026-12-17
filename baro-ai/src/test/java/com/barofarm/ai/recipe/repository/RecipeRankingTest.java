package com.barofarm.ai.recipe.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class RecipeRankingTest {
    @Test
    void combinesBothRanksBeforeTruncatingAndPreservesBaseTies() {
        var ingredientRanking = List.of("a", "b", "c", "d");
        assertThat(RecipeRepository.fuse(ingredientRanking, List.of())).containsExactly("a", "b", "c");
        assertThat(RecipeRepository.fuse(ingredientRanking, List.of("b", "a", "d"))).containsExactly("a", "b", "d");
        assertThat(RecipeRepository.fuse(ingredientRanking, List.of("x", "d"))).containsExactly("d", "a", "b");
    }
}
