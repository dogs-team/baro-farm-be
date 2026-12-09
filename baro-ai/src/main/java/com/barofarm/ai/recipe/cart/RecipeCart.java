package com.barofarm.ai.recipe.cart;

import java.util.List;
import java.util.UUID;

public interface RecipeCart {
    List<UUID> productIds(UUID userId);
}
