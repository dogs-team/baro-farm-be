package com.barofarm.ai.ingredient.service;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 한 요청에서 공유하는 불변 사전. 게시되지 않은 이름은 자기 자신과만 일치한다. */
public final class IngredientAliases {
    public static final IngredientAliases EMPTY = new IngredientAliases(0, List.of());

    private final long version;
    private final Map<String, List<String>> byName;

    public record ProductProof(String name, String text, String context, String quote, String form) { }

    private final Set<String> deferredProducts;
    private final Map<String, ProductProof> approvedProducts;
    private final boolean namePolicy;

    public IngredientAliases(long version, List<List<String>> groups) {
        this(version, groups, Set.of(), Map.of(), true);
    }

    public static IngredientAliases published(long version, int schema, List<List<String>> groups,
                                              Set<String> deferred, Map<String, ProductProof> approved) {
        return schema >= 3 ? new IngredientAliases(version, groups)
            : new IngredientAliases(version, groups, deferred, approved, false);
    }

    private IngredientAliases(long version, List<List<String>> groups, Set<String> deferredProducts,
                             Map<String, ProductProof> approvedProducts, boolean namePolicy) {
        this.namePolicy = namePolicy;
        this.approvedProducts = Map.copyOf(approvedProducts);
        this.deferredProducts = Set.copyOf(deferredProducts);
        this.version = version;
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
        byName = Map.copyOf(index);
    }

    public boolean productConfirmed(String required, String id, String name, ProductProof current) {
        if (namePolicy) {
            return matches(required, name);
        }
        if (deferredProducts.contains(id) && matches(required, name)) {
            return false;
        }
        return java.util.Objects.equals(required, name)
            || current != null && current.name().equals(name) && current.equals(approvedProducts.get(id));
    }

    public long version() {
        return version;
    }

    public List<String> names(String name) {
        return name == null ? List.of() : byName.getOrDefault(name, List.of(name));
    }

    public boolean matches(String left, String right) {
        return right != null && names(left).contains(right);
    }

    public List<List<String>> groups(Collection<String> terms) {
        return terms.stream().map(this::names).distinct().toList();
    }
}
