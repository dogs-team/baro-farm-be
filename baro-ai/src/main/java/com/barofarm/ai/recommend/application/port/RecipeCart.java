package com.barofarm.ai.recommend.application.port;

import java.util.List;
import java.util.UUID;

public interface RecipeCart {
    List<UUID> productIds(UUID userId);
}
