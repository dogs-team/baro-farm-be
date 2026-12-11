package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.ingredient.dto.IngredientEvidence;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Stream;

/** 변경된 재료와 연결된 이름만 다시 묶고, 나머지 묶음은 그대로 둔다. */
final class AffectedAliasGroups {
    private final ObjectMapper json;
    private final IngredientAiService model;
    private final Function<String, List<IngredientEvidence>> evidence;
    private final Map<String, Set<String>> neighbors = new TreeMap<>();
    private final Set<List<String>> blocked = new HashSet<>();
    private final Map<List<String>, IngredientAiService.Decision> judgments = new HashMap<>();

    AffectedAliasGroups(ObjectMapper json, IngredientAiService model,
                        Function<String, List<IngredientEvidence>> evidence) {
        this.json = json;
        this.model = model;
        this.evidence = evidence;
    }

    private ObjectNode priorReviews;
    private ObjectNode reviews;

    ArrayNode rebuild(ObjectNode head, Set<String> changed, ObjectNode proposals) {
        proposals.properties().forEach(entry -> entry.getValue().forEach(n -> connect(entry.getKey(), n.asText())));
        for (var group : head.path("groups")) {
            var names = group.path("names");
            names.forEach(a -> names.forEach(b -> connect(a.asText(), b.asText())));
        }
        head.path("withdrawn").forEach(edge -> blocked.add(pair(edge.get(0).asText(), edge.get(1).asText())));
        var affected = new TreeSet<>(changed);
        var todo = new ArrayDeque<>(changed);
        while (!todo.isEmpty()) {
            for (var name : neighbors.getOrDefault(todo.remove(), Set.of())) {
                if (affected.add(name)) {
                    todo.add(name);
                }
            }
        }

        priorReviews = head.withObjectProperty("reviewPairs");
        reviews = priorReviews.deepCopy();
        priorReviews.properties().forEach(entry -> {
            if (entry.getValue().required("names").valueStream().anyMatch(n -> affected.contains(n.asText()))) {
                reviews.remove(entry.getKey());
            }
        });
        head.set("reviewPairs", reviews);
        var result = json.createArrayNode();
        for (var group : head.path("groups")) {
            if (!affected.contains(group.path("names").get(0).asText())) {
                result.add(group);
            }
        }
        var groups = new ArrayList<Set<String>>();
        for (var name : affected) {
            if (!evidence.apply(name).isEmpty()) {
                groups.add(new TreeSet<>(Set.of(name)));
            }
        }
        // Record every proposed pair even when a different edge later prevents a group merge.
        for (var name : affected) {
            for (var other : neighbors.getOrDefault(name, Set.of())) {
                if (name.compareTo(other) < 0 && !evidence.apply(name).isEmpty() && !evidence.apply(other).isEmpty()) {
                    verified(name, other);
                }
            }
        }
        // Merge only when every cross-pair is accepted.
        for (var a : affected) {
            for (var b : neighbors.getOrDefault(a, Set.of())) {
                if (a.compareTo(b) >= 0) {
                    continue;
                }
                var left = containing(groups, a);
                var right = containing(groups, b);
                if (left != null && right != null && left != right && left.stream()
                    .allMatch(x -> right.stream().allMatch(y -> verified(x, y)))) {
                    left.addAll(right);
                    groups.remove(right);
                }
            }
        }
        groups.stream().filter(g -> g.size() > 1).forEach(g -> result.add(group(g)));
        return result;
    }

    private static Set<String> containing(List<Set<String>> groups, String name) {
        return groups.stream().filter(g -> g.contains(name)).findFirst().orElse(null);
    }

    private void connect(String a, String b) {
        if (!a.equals(b)) {
            neighbors.computeIfAbsent(a, ignored -> new TreeSet<>()).add(b);
            neighbors.computeIfAbsent(b, ignored -> new TreeSet<>()).add(a);
        }
    }

    private static List<String> pair(String a, String b) {
        return a.compareTo(b) < 0 ? List.of(a, b) : List.of(b, a);
    }

    private boolean verified(String a, String b) {
        var key = pair(a, b);
        if (blocked.contains(key)) {
            return false;
        }
        if (!judgments.containsKey(key)) {
            var left = evidence.apply(key.getFirst());
            var right = evidence.apply(key.getLast());
            var form = left.getFirst().form();
            boolean compatible = Stream.concat(left.stream(), right.stream())
                .allMatch(row -> row.form().equals(form));
            if (!compatible) {
                judgments.put(key, null);
                return false;
            }
            var decision = model.verify(left, right);
            judgments.put(key, decision);
            if (!decision.accepted()) {
                String id = IngredientEvidence.digest(json, key);
                var sources = Stream.concat(left.stream(), right.stream()).toList();
                String revision = IngredientEvidence.digest(json, List.of(key, sources, decision.votes()));
                var previous = priorReviews.path(id);
                String status = revision.equals(previous.path("revision").asText())
                    ? previous.required("status").asText() : "PENDING";
                var review = reviews.putObject(id);
                review.put("revision", revision).put("status", status);
                review.set("names", json.valueToTree(key));
                review.set("votes", json.valueToTree(decision.votes()));
                review.set("sources", json.valueToTree(sources));
                var counts = review.putObject("counts");
                for (String name : key) {
                    var votes = decision.votes().stream().filter(v -> v.name().equals(name)).toList();
                    counts.putObject(name).put("total", votes.size())
                        .put("same", votes.stream().filter(v -> "SAME".equals(v.decision())).count());
                }
            }
        }
        var decision = judgments.get(key);
        return decision != null && (decision.accepted()
            || "APPROVE".equals(reviews.path(IngredientEvidence.digest(json, key)).path("status").asText()));
    }

    List<IngredientEvidence> citations(Set<String> names) {
        return names.stream().flatMap(name -> evidence.apply(name).stream()).distinct().toList();
    }

    private JsonNode group(Set<String> names) {
        var sources = citations(names);
        var pairs = new ArrayList<Object>();
        names.forEach(a -> names.stream().filter(b -> a.compareTo(b) < 0).forEach(b -> {
            var key = pair(a, b);
            pairs.add(Map.of("names", key, "votes", judgments.get(key).votes()));
        }));
        return json.valueToTree(Map.of("names", names, "groupId", IngredientEvidence.digest(json, names),
            "evidence", sources, "votes", pairs, "form", sources.getFirst().form()));
    }
}
