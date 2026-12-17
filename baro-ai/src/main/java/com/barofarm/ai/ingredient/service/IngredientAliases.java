package com.barofarm.ai.ingredient.service;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 추천 요청 한 건에서 ‘계란’과 ‘달걀’처럼 같은 재료를 가리키는 이름을 함께 찾는다. */
public final class IngredientAliases {
    public static final IngredientAliases EMPTY = new IngredientAliases(0, List.of());

    private static final int NAME_BASED_SCHEMA = 3;

    private final long version;
    private final Map<String, List<String>> namesByAlias;

    /** 같은 상품 ID의 재료명, 상품명, 상품 분류명, 인용 문구, 가공품 종류를 사전에 적힌 값과 대조할 때 쓴다. */
    public record ProductProof(String name, String text, String context, String quote, String form) { }

    private final Set<String> deferredProducts;
    private final Map<String, ProductProof> publishedProofsByProductId;
    private final boolean useNamesOnly;

    public IngredientAliases(long version, List<List<String>> groups) {
        this(version, groups, Set.of(), Map.of(), true);
    }

    /** 사전 형식 3부터는 같은 재료로 등록된 이름을 모든 상품에 공통으로 적용한다. */
    public static IngredientAliases published(long version, int schema, List<List<String>> groups,
                                              Set<String> deferred, Map<String, ProductProof> approved) {
        if (schema >= NAME_BASED_SCHEMA) {
            return new IngredientAliases(version, groups);
        }
        return new IngredientAliases(version, groups, deferred, approved, false);
    }

    private IngredientAliases(long version, List<List<String>> groups, Set<String> deferredProducts,
                             Map<String, ProductProof> publishedProofsByProductId, boolean useNamesOnly) {
        this.useNamesOnly = useNamesOnly;
        this.publishedProofsByProductId = Map.copyOf(publishedProofsByProductId);
        this.deferredProducts = Set.copyOf(deferredProducts);
        this.version = version;
        this.namesByAlias = indexGroups(groups);
    }

    private static Map<String, List<String>> indexGroups(List<List<String>> groups) {
        Map<String, List<String>> index = new HashMap<>();
        for (var group : groups) {
            var names = group.stream().sorted().toList();
            if (names.size() < 2) {
                throw new IllegalArgumentException("Incomplete ingredient group");
            }
            for (String name : names) {
                if (name.isBlank() || index.putIfAbsent(name, names) != null) {
                    throw new IllegalArgumentException("Invalid or overlapping ingredient name");
                }
            }
        }
        return Map.copyOf(index);
    }

    /** 장바구니 상품이나 구매 후보의 재료명을 레시피의 재료명과 같은 것으로 볼지 판단한다. */
    public boolean productConfirmed(String requiredName, String productId, String ingredientName,
                                    ProductProof current) {
        if (useNamesOnly) {
            return matches(requiredName, ingredientName);
        }

        // 사전 형식 3 미만에서는 재료 판정을 보류한 상품을 이름만 보고 선택하지 않는다.
        if (deferredProducts.contains(productId) && matches(requiredName, ingredientName)) {
            return false;
        }
        if (Objects.equals(requiredName, ingredientName)) {
            return true;
        }

        return matchesPublishedProduct(productId, ingredientName, current);
    }

    /**
     * 예전 사전은 ‘계란’ 대신 쓸 수 있는 ‘달걀’ 상품을 하나씩 기록했다.
     * 같은 상품 ID라도 판매명이나 상품 분류명이 바뀌면 예전 사전에 기록한 재료명을 그대로 쓸 수 없다.
     */
    private boolean matchesPublishedProduct(String productId, String ingredientName, ProductProof current) {
        if (current == null || !current.name().equals(ingredientName)) {
            return false;
        }
        ProductProof published = publishedProofsByProductId.get(productId);
        return current.equals(published);
    }

    public long version() {
        return version;
    }

    /** 별칭이 없는 재료도 원래 이름으로 검색할 수 있게 한다. */
    public List<String> names(String name) {
        return name == null ? List.of() : namesByAlias.getOrDefault(name, List.of(name));
    }

    public boolean matches(String left, String right) {
        return right != null && names(left).contains(right);
    }

    /** 계란과 달걀이 같은 재료로 등록돼 있으면 먼저 나온 위치에서만 두 이름을 함께 반환한다. */
    public List<List<String>> groups(Collection<String> terms) {
        return terms.stream().map(this::names).distinct().toList();
    }
}
