package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.dto.IngredientEvidence;
import com.barofarm.ai.ingredient.prompt.IngredientPrompts;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import org.springframework.stereotype.Component;

/** 모델로 두 재료가 같은지 판단한다. 호출이 실패하면 작업을 남겨 두고, DIFFERENT와 DEFER는 완료된 판정으로 처리한다. */
@Component
class IngredientAiService {
    record Proposals(List<String> names) { }
    record Verdict(String decision, String sourceId, String reason) { }
    record Verdicts(List<Verdict> verdicts) { }

    private final LlmGateway model;
    private final ObjectMapper json;
    private final IngredientAliasRepository store;

    IngredientAiService(LlmGateway model, ObjectMapper json, IngredientAliasRepository store) {
        this.model = model;
        this.json = json;
        this.store = store;
    }

    List<String> suggest(String name, List<IngredientEvidence> rows) {
        var samples = distinct(rows).stream().limit(12).toList();
        var cache = cachePath("suggest", List.of(name, samples));
        var saved = store.request("GET", cache, null).path("_source").path("value");
        if (saved.isArray()) {
            return saved.valueStream().map(JsonNode::asText).toList();
        }
        var result = model.call(LlmCallKind.BATCH, IngredientPrompts.SUGGEST_ALIASES
            + json.valueToTree(Map.of("name", name, "examples", samples)), Proposals.class).orElseThrow();
        var names = result.names().stream().map(String::strip).filter(s -> !s.isEmpty() && !s.equals(name))
            .distinct().limit(3).toList();
        store.request("PUT", cache, Map.of("value", names));
        return names;
    }

    record Vote(String name, String sourceId, String text, String quote, String referenceId,
                String decision, String reason) { }

    record Decision(boolean accepted, List<Vote> votes) { }

    Decision verify(List<IngredientEvidence> left, List<IngredientEvidence> right) {
        var anchorPath = cachePath("anchors-v3", List.of(left.getFirst().name(), right.getFirst().name())
            .stream().sorted().toList());
        var saved = store.request("GET", anchorPath, null).path("_source");
        var firstAnchor = reference(left, saved);
        var secondAnchor = reference(right, saved);
        var anchors = json.valueToTree(Map.of(firstAnchor.name(), context(firstAnchor),
            secondAnchor.name(), context(secondAnchor)));
        if (!anchors.equals(saved)) {
            store.request("PUT", anchorPath, anchors);
        }
        var a = titles(left);
        var b = titles(right);
        var votes = new ArrayList<Vote>();
        if (a.isEmpty() && b.isEmpty()) {
            var leftRows = distinct(left);
            var rightRows = distinct(right);
            var anchor = secondAnchor;
            votes.addAll(compare(leftRows, anchor));
            // The anchor was already compared. Validate the remaining recipe contexts once.
            var remaining = rightRows.stream().filter(row -> !context(row).equals(context(anchor))).toList();
            votes.addAll(compare(remaining, firstAnchor));
            return new Decision(votes.stream().allMatch(v -> "SAME".equals(v.decision())), List.copyOf(votes));
        }
        var first = compare(a, secondAnchor);
        var second = compare(b, firstAnchor);
        votes.addAll(first);
        votes.addAll(second);
        return new Decision(reachesThreshold(first) && reachesThreshold(second), List.copyOf(votes));
    }

    private static boolean reachesThreshold(List<Vote> votes) {
        long same = votes.stream().filter(v -> "SAME".equals(v.decision())).count();
        return 3 * same >= 2L * votes.size();
    }

    private static final Comparator<IngredientEvidence> ORDER = Comparator
        .comparing((IngredientEvidence r) -> r.sourceId().startsWith("product/"))
        .thenComparing(r -> !r.quote().contains(r.name()))
        .thenComparing(IngredientEvidence::text).thenComparing(IngredientEvidence::context)
        .thenComparing(IngredientEvidence::quote).thenComparing(IngredientEvidence::sourceId);

    private IngredientEvidence reference(List<IngredientEvidence> rows, JsonNode saved) {
        var prior = saved.path(rows.getFirst().name());
        if (prior.isArray()) {
            var key = prior.valueStream().map(JsonNode::asText).toList();
            var found = rows.stream().filter(row -> key.equals(context(row))).min(ORDER);
            if (found.isPresent()) {
                return found.get();
            }
        }
        return rows.stream().min(ORDER).orElseThrow();
    }

    private static List<IngredientEvidence> titles(List<IngredientEvidence> rows) {
        var unique = new TreeMap<String, IngredientEvidence>();
        rows.stream().filter(row -> row.sourceId().startsWith("product/"))
            .forEach(row -> unique.merge(row.text(), row, (x, y) -> ORDER.compare(x, y) <= 0 ? x : y));
        return List.copyOf(unique.values());
    }

    private String comparisonId(IngredientEvidence row, IngredientEvidence reference) {
        var ends = List.of(context(row), context(reference)).stream()
            .sorted(Comparator.comparing(c -> c.getFirst())).toList();
        return "vote-v3-" + IngredientEvidence.digest(json, List.of("gpt-6-luna", ends));
    }

    private List<Vote> compare(List<IngredientEvidence> rows, IngredientEvidence reference) {
        var result = new ArrayList<Vote>();
        for (int offset = 0; offset < rows.size(); offset += 120) {
            var window = rows.subList(offset, Math.min(rows.size(), offset + 120));
            var ids = window.stream().map(r -> comparisonId(r, reference)).toList();
            var docs = store.request("POST", "/ingredient-alias/_mget", Map.of("ids", ids)).required("docs");
            if (docs.size() != window.size()) {
                throw new IllegalStateException("Incomplete vote lookup");
            }
            var missing = new ArrayList<IngredientEvidence>();
            for (int i = 0; i < docs.size(); i++) {
                var doc = docs.get(i);
                if (!doc.required("_id").asText().equals(ids.get(i))) {
                    throw new IllegalStateException("Unexpected vote lookup result");
                }
                if (doc.required("found").asBoolean()) {
                    var value = doc.required("_source");
                    result.add(vote(window.get(i), reference, value.required("decision").asText(),
                        value.required("reason").asText()));
                } else {
                    missing.add(window.get(i));
                }
            }
            result.addAll(judgeMissing(missing, reference));
        }
        return result.stream().sorted(Comparator.comparing(Vote::text).thenComparing(Vote::sourceId)
            .thenComparing(Vote::quote)).toList();
    }

    private List<Vote> judgeMissing(List<IngredientEvidence> missing, IngredientEvidence reference) {
        if (missing.isEmpty()) {
            return List.of();
        }
        if (missing.size() <= 12) {
            return persistBatch(missing, reference);
        }
        // Only independent, uncached comparisons run together. The dictionary publishes after all succeed.
        var tasks = new ArrayList<Callable<List<Vote>>>();
        for (int i = 0; i < missing.size(); i += 12) {
            var batch = missing.subList(i, Math.min(missing.size(), i + 12));
            tasks.add(() -> persistBatch(batch, reference));
        }
        var results = new ArrayList<Vote>();
        try (var pool = Executors.newFixedThreadPool(Math.min(4, tasks.size()))) {
            for (var task : pool.invokeAll(tasks)) {
                results.addAll(task.get());
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ingredient verification interrupted", failure);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw new IllegalStateException("Ingredient verification failed", failure);
        }
        return results;
    }

    private List<Vote> persistBatch(List<IngredientEvidence> batch, IngredientEvidence reference) {
        var answers = judgeBatch(reference, batch);
        var writes = new StringBuilder();
        var result = new ArrayList<Vote>();
        var missing = new ArrayList<IngredientEvidence>();
        for (int j = 0; j < batch.size(); j++) {
            var row = batch.get(j);
            var answer = answers.get(Integer.toString(j));
            if (answer == null) {
                missing.add(row);
                continue;
            }
            var value = vote(row, reference, answer.decision(), answer.reason());
            var id = comparisonId(row, reference);
            writes.append(json.valueToTree(Map.of("index", Map.of("_id", id))).toString())
                .append('\n').append(json.valueToTree(value).toString()).append('\n');
            result.add(value);
        }
        if (!writes.isEmpty()) {
            var response = store.request("POST", "/ingredient-alias/_bulk", writes.toString());
            if (response.required("errors").asBoolean()) {
                throw new IllegalStateException("Incomplete vote persistence");
            }
        }
        if (!missing.isEmpty()) {
            if (batch.size() == 1) {
                throw new IllegalStateException("Invalid verdict for " + batch.getFirst().sourceId());
            }
            int chunk = (batch.size() + 1) / 2;
            for (int i = 0; i < missing.size(); i += chunk) {
                result.addAll(persistBatch(missing.subList(i, Math.min(missing.size(), i + chunk)), reference));
            }
        }
        return result;
    }

    private static Vote vote(IngredientEvidence row, IngredientEvidence reference, String decision, String reason) {
        return new Vote(row.name(), row.sourceId(), row.text(), row.quote(), reference.sourceId(), decision, reason);
    }

    private String cachePath(String task, Object input) {
        return "/ingredient-alias/_doc/judgment-" + IngredientEvidence.digest(json,
            List.of("ingredient-delta-v1", "gpt-6-luna", task, input));
    }

    private Map<String, Verdict> judgeBatch(IngredientEvidence reference, List<IngredientEvidence> batch) {
        var occurrences = new ArrayList<IngredientEvidence>();
        for (var row : batch) {
            occurrences.add(new IngredientEvidence(row.name(), Integer.toString(occurrences.size()), row.quote(),
                row.text(), row.form(), row.context(), row.step()));
        }
        var prompt = IngredientPrompts.JUDGE_ALIAS_EVIDENCE
            + json.valueToTree(Map.of("reference", reference, "occurrences", occurrences));
        var answer = model.call(LlmCallKind.BATCH, prompt, Verdicts.class).orElseThrow().verdicts();
        var valid = new LinkedHashMap<String, Verdict>();
        var seen = new java.util.HashSet<String>();
        if (answer != null) {
            for (var v : answer) {
                if (v == null || v.sourceId() == null) {
                    continue;
                }
                if (!seen.add(v.sourceId())) {
                    valid.remove(v.sourceId());
                } else if (v.decision() != null && List.of("SAME", "DIFFERENT", "DEFER").contains(v.decision())
                    && v.reason() != null && !v.reason().isBlank()) {
                    valid.put(v.sourceId(), v);
                }
            }
        }
        return valid;
    }

    private static List<String> context(IngredientEvidence row) {
        return List.of(row.name(), row.text(), row.quote(), row.context(), row.form());
    }

    private static List<IngredientEvidence> distinct(List<IngredientEvidence> rows) {
        var unique = new LinkedHashMap<List<String>, IngredientEvidence>();
        for (var row : rows) {
            unique.putIfAbsent(context(row), row);
        }
        return new ArrayList<>(unique.values());
    }
}
