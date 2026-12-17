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
    /** 모델이 제안한 이름과 이미 게시된 별칭을 모두 포함한다. 연결만으로 같은 재료라고 확정하지 않는다. */
    private final Map<String, Set<String>> neighbors = new TreeMap<>();
    /** 관리자가 별칭 관계를 철회한 두 이름은 다른 이름을 거쳐서도 다시 합치지 않는다. */
    private final Set<List<String>> blocked = new HashSet<>();
    /** 가공 형태가 달라 모델에 묻지 않은 쌍은 null로 표시해 아직 비교하지 않은 쌍과 구분한다. */
    private final Map<List<String>, IngredientAiService.Decision> judgments = new HashMap<>();

    private ObjectNode priorReviews;
    private ObjectNode reviews;

    AffectedAliasGroups(ObjectMapper json, IngredientAiService model,
                        Function<String, List<IngredientEvidence>> evidence) {
        this.json = json;
        this.model = model;
        this.evidence = evidence;
    }

    /** 변경된 이름과 연결된 별칭 묶음을 다시 만들고 검토가 필요한 이름 쌍을 사전에 기록한다. */
    ArrayNode rebuild(ObjectNode head, Set<String> changed, ObjectNode proposals) {
        var publishedGroups = head.path("groups");
        indexConnections(proposals, publishedGroups);
        for (var withdrawal : head.path("withdrawn")) {
            blocked.add(pair(withdrawal.get(0).asText(), withdrawal.get(1).asText()));
        }
        var affected = connectedNames(changed);
        resetAffectedReviews(head, affected);

        var result = json.createArrayNode();
        for (var group : publishedGroups) {
            // 기존 묶음의 이름은 모두 서로 연결되어 있어 첫 이름으로 전체의 갱신 여부를 알 수 있다.
            if (!affected.contains(group.path("names").get(0).asText())) {
                result.add(group);
            }
        }

        var groups = separateNamesWithEvidence(affected);
        verifyCandidatePairs(affected);
        mergeVerifiedGroups(affected, groups);
        for (var names : groups) {
            if (names.size() > 1) {
                result.add(group(names));
            }
        }
        return result;
    }

    private void indexConnections(ObjectNode proposals, JsonNode publishedGroups) {
        for (var proposal : proposals.properties()) {
            for (var alias : proposal.getValue()) {
                connect(proposal.getKey(), alias.asText());
            }
        }
        for (var group : publishedGroups) {
            var names = group.path("names");
            for (var name : names) {
                for (var other : names) {
                    connect(name.asText(), other.asText());
                }
            }
        }
    }

    /** 바뀐 이름과 직접 연결된 별칭뿐 아니라 그 별칭에 연결된 이름도 다시 확인한다. */
    private Set<String> connectedNames(Set<String> changed) {
        var affected = new TreeSet<>(changed);
        var pending = new ArrayDeque<>(changed);
        while (!pending.isEmpty()) {
            for (var name : neighbors.getOrDefault(pending.remove(), Set.of())) {
                if (affected.add(name)) {
                    pending.add(name);
                }
            }
        }
        return affected;
    }

    private void resetAffectedReviews(ObjectNode head, Set<String> affected) {
        priorReviews = head.withObjectProperty("reviewPairs");
        reviews = priorReviews.deepCopy();
        for (var entry : priorReviews.properties()) {
            var names = entry.getValue().required("names");
            if (names.valueStream().anyMatch(name -> affected.contains(name.asText()))) {
                reviews.remove(entry.getKey());
            }
        }
        head.set("reviewPairs", reviews);
    }

    private List<Set<String>> separateNamesWithEvidence(Set<String> affected) {
        var groups = new ArrayList<Set<String>>();
        for (var name : affected) {
            if (!evidence.apply(name).isEmpty()) {
                groups.add(new TreeSet<>(Set.of(name)));
            }
        }
        return groups;
    }

    /** 묶음 전체를 합칠 수 없더라도 관리자가 개별 후보를 검토할 수 있도록 먼저 각 쌍을 판정한다. */
    private void verifyCandidatePairs(Set<String> affected) {
        for (var name : affected) {
            for (var other : neighbors.getOrDefault(name, Set.of())) {
                if (name.compareTo(other) >= 0) {
                    continue;
                }
                if (!evidence.apply(name).isEmpty() && !evidence.apply(other).isEmpty()) {
                    verified(name, other);
                }
            }
        }
    }

    private void mergeVerifiedGroups(Set<String> affected, List<Set<String>> groups) {
        for (var name : affected) {
            for (var other : neighbors.getOrDefault(name, Set.of())) {
                if (name.compareTo(other) >= 0) {
                    continue;
                }
                var left = containing(groups, name);
                var right = containing(groups, other);
                if (left == null || right == null || left == right) {
                    continue;
                }
                if (allPairsVerified(left, right)) {
                    left.addAll(right);
                    groups.remove(right);
                }
            }
        }
    }

    /** 두 묶음을 합치려면 양쪽에서 어떤 이름을 하나씩 고르더라도 같은 재료로 확인돼야 한다. */
    private boolean allPairsVerified(Set<String> left, Set<String> right) {
        for (String name : left) {
            for (String other : right) {
                if (!verified(name, other)) {
                    return false;
                }
            }
        }
        return true;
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

    private boolean verified(String first, String second) {
        var key = pair(first, second);
        if (blocked.contains(key)) {
            return false;
        }
        if (!judgments.containsKey(key)) {
            judgePair(key);
        }
        var decision = judgments.get(key);
        if (decision == null) {
            return false;
        }
        if (decision.accepted()) {
            return true;
        }
        String reviewId = IngredientEvidence.digest(json, key);
        return "APPROVE".equals(reviews.path(reviewId).path("status").asText());
    }

    private void judgePair(List<String> key) {
        var left = evidence.apply(key.getFirst());
        var right = evidence.apply(key.getLast());
        var form = left.getFirst().form();
        boolean sameForm = Stream.concat(left.stream(), right.stream()).allMatch(row -> row.form().equals(form));
        if (!sameForm) {
            judgments.put(key, null);
            return;
        }
        var decision = model.verify(left, right);
        judgments.put(key, decision);
        if (!decision.accepted()) {
            var sources = Stream.concat(left.stream(), right.stream()).toList();
            saveReview(key, sources, decision.votes());
        }
    }

    /** 같은 이름 쌍이라도 상품이나 레시피의 근거 또는 모델의 답이 달라지면 관리자가 다시 검토해야 한다. */
    private void saveReview(List<String> key, List<IngredientEvidence> sources, List<IngredientAiService.Vote> votes) {
        String id = IngredientEvidence.digest(json, key);
        String revision = IngredientEvidence.digest(json, List.of(key, sources, votes));
        var previous = priorReviews.path(id);
        String status = revision.equals(previous.path("revision").asText())
            ? previous.required("status").asText() : "PENDING";
        var review = reviews.putObject(id);
        review.put("revision", revision).put("status", status);
        review.set("names", json.valueToTree(key));
        review.set("votes", json.valueToTree(votes));
        review.set("sources", json.valueToTree(sources));
        var counts = review.putObject("counts");
        for (String name : key) {
            var nameVotes = votes.stream().filter(vote -> vote.name().equals(name)).toList();
            long same = nameVotes.stream().filter(vote -> "SAME".equals(vote.decision())).count();
            counts.putObject(name).put("total", nameVotes.size()).put("same", same);
        }
    }

    List<IngredientEvidence> citations(Set<String> names) {
        return names.stream().flatMap(name -> evidence.apply(name).stream()).distinct().toList();
    }

    private JsonNode group(Set<String> names) {
        var sources = citations(names);
        var pairs = new ArrayList<Object>();
        for (String name : names) {
            for (String other : names) {
                if (name.compareTo(other) < 0) {
                    var key = pair(name, other);
                    pairs.add(Map.of("names", key, "votes", judgments.get(key).votes()));
                }
            }
        }
        return json.valueToTree(Map.of("names", names, "groupId", IngredientEvidence.digest(json, names),
            "evidence", sources, "votes", pairs, "form", sources.getFirst().form()));
    }
}
