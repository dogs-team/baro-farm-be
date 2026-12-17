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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.function.BinaryOperator;
import org.springframework.stereotype.Component;

/** 상품명과 레시피에서 두 이름이 실제로 같은 재료를 뜻하는지 모델의 답을 모아 판단한다. */
@Component
class IngredientAiService {
    private static final int MAX_SUGGESTION_EXAMPLES = 12;
    private static final int MAX_SUGGESTIONS = 3;
    private static final int CACHE_LOOKUP_SIZE = 120;
    private static final int MODEL_BATCH_SIZE = 12;
    private static final int MAX_PARALLEL_CALLS = 4;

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

    /** 같은 이름과 예문으로 다시 요청하면 저장해 둔 별칭 후보를 반환한다. */
    List<String> suggest(String name, List<IngredientEvidence> rows) {
        var samples = distinct(rows).stream().limit(MAX_SUGGESTION_EXAMPLES).toList();
        var cache = cachePath("suggest", List.of(name, samples));
        var saved = store.request("GET", cache, null).path("_source").path("value");
        if (saved.isArray()) {
            return saved.valueStream().map(JsonNode::asText).toList();
        }
        var names = proposeNames(name, samples);
        store.request("PUT", cache, Map.of("value", names));
        return names;
    }

    private List<String> proposeNames(String name, List<IngredientEvidence> samples) {
        var result = model.call(LlmCallKind.BATCH, IngredientPrompts.SUGGEST_ALIASES
            + json.valueToTree(Map.of("name", name, "examples", samples)), Proposals.class).orElseThrow();
        return result.names().stream()
            .map(String::strip)
            .filter(candidate -> !candidate.isEmpty() && !candidate.equals(name))
            .distinct()
            .limit(MAX_SUGGESTIONS)
            .toList();
    }

    record Vote(String name, String sourceId, String text, String quote, String referenceId,
                String decision, String reason) { }

    record Decision(boolean accepted, List<Vote> votes) { }

    /** 두 이름에 대해 각각 대표 문구를 하나씩 골라 상대편 상품명이나 레시피와 비교한다. */
    Decision verify(List<IngredientEvidence> left, List<IngredientEvidence> right) {
        var names = List.of(left.getFirst().name(), right.getFirst().name()).stream().sorted().toList();
        var anchorPath = cachePath("anchors-v3", names);
        var saved = store.request("GET", anchorPath, null).path("_source");
        var leftReference = reference(left, saved);
        var rightReference = reference(right, saved);
        saveReferencesIfChanged(anchorPath, saved, leftReference, rightReference);

        var leftTitles = distinctProductTitles(left);
        var rightTitles = distinctProductTitles(right);
        if (leftTitles.isEmpty() && rightTitles.isEmpty()) {
            return verifyRecipes(left, right, leftReference, rightReference);
        }

        var leftVotes = compare(leftTitles, rightReference);
        var rightVotes = compare(rightTitles, leftReference);
        var votes = new ArrayList<>(leftVotes);
        votes.addAll(rightVotes);
        boolean accepted = reachesThreshold(leftVotes) && reachesThreshold(rightVotes);
        return new Decision(accepted, List.copyOf(votes));
    }

    private void saveReferencesIfChanged(String anchorPath, JsonNode saved,
                                         IngredientEvidence leftReference, IngredientEvidence rightReference) {
        var anchors = json.valueToTree(Map.of(leftReference.name(), context(leftReference),
            rightReference.name(), context(rightReference)));
        if (!anchors.equals(saved)) {
            store.request("PUT", anchorPath, anchors);
        }
    }

    /** 상품명이 하나도 없으면 레시피에서 비교한 모든 문구가 같은 재료를 가리켜야 한다. */
    private Decision verifyRecipes(List<IngredientEvidence> left, List<IngredientEvidence> right,
                                   IngredientEvidence leftReference, IngredientEvidence rightReference) {
        var leftRecipes = distinct(left);
        var rightRecipes = distinct(right);
        var votes = new ArrayList<>(compare(leftRecipes, rightReference));

        // 두 대표 문구는 이미 비교했으므로 순서를 바꿔 다시 묻지 않는다.
        var remaining = rightRecipes.stream()
            .filter(row -> !context(row).equals(context(rightReference)))
            .toList();
        votes.addAll(compare(remaining, leftReference));
        boolean accepted = votes.stream().allMatch(vote -> "SAME".equals(vote.decision()));
        return new Decision(accepted, List.copyOf(votes));
    }

    /** 각 이름의 상품명 중 3분의 2 이상이 같은 재료로 판정돼야 한다. 상품명이 없는 쪽은 통과한다. */
    private static boolean reachesThreshold(List<Vote> votes) {
        long same = votes.stream().filter(v -> "SAME".equals(v.decision())).count();
        return 3 * same >= 2L * votes.size();
    }

    private static final Comparator<IngredientEvidence> ORDER = Comparator
        .comparing((IngredientEvidence r) -> r.sourceId().startsWith("product/"))
        .thenComparing(r -> !r.quote().contains(r.name()))
        .thenComparing(IngredientEvidence::text).thenComparing(IngredientEvidence::context)
        .thenComparing(IngredientEvidence::quote).thenComparing(IngredientEvidence::sourceId);

    /** 새 상품이 추가되더라도 기존 대표 문구가 남아 있으면 같은 기준으로 비교한다. */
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

    /** 동일한 판매명이 여러 상품에 쓰여도 한 번만 판정해야 중복 등록이 결과에 영향을 주지 않는다. */
    private static List<IngredientEvidence> distinctProductTitles(List<IngredientEvidence> rows) {
        var unique = new TreeMap<String, IngredientEvidence>();
        for (var row : rows) {
            if (row.sourceId().startsWith("product/")) {
                unique.merge(row.text(), row, BinaryOperator.minBy(ORDER));
            }
        }
        return List.copyOf(unique.values());
    }

    /** 두 재료의 순서가 바뀌어도 저장한 비교 결과를 찾을 수 있도록 이름 순으로 정렬한다. */
    private String comparisonId(IngredientEvidence row, IngredientEvidence reference) {
        var ends = List.of(context(row), context(reference)).stream()
            .sorted(Comparator.comparing(c -> c.getFirst())).toList();
        return "vote-v3-" + IngredientEvidence.digest(json, List.of("gpt-6-luna", ends));
    }

    private List<Vote> compare(List<IngredientEvidence> rows, IngredientEvidence reference) {
        var votes = new ArrayList<Vote>();
        for (int offset = 0; offset < rows.size(); offset += CACHE_LOOKUP_SIZE) {
            int end = Math.min(rows.size(), offset + CACHE_LOOKUP_SIZE);
            votes.addAll(compareBatch(rows.subList(offset, end), reference));
        }
        return votes.stream().sorted(Comparator.comparing(Vote::text).thenComparing(Vote::sourceId)
            .thenComparing(Vote::quote)).toList();
    }

    /** 두 문구를 이미 비교했다면 저장된 판정을 쓰고, 나머지만 모델에 보낸다. */
    private List<Vote> compareBatch(List<IngredientEvidence> rows, IngredientEvidence reference) {
        var ids = rows.stream().map(row -> comparisonId(row, reference)).toList();
        var documents = store.request("POST", "/ingredient-alias/_mget", Map.of("ids", ids)).required("docs");
        if (documents.size() != rows.size()) {
            throw new IllegalStateException("Incomplete vote lookup");
        }

        var votes = new ArrayList<Vote>();
        var missing = new ArrayList<IngredientEvidence>();
        for (int index = 0; index < documents.size(); index++) {
            var document = documents.get(index);
            // 순서가 어긋나면 다른 상품이나 레시피의 판정을 가져오므로 문서 ID까지 확인한다.
            if (!document.required("_id").asText().equals(ids.get(index))) {
                throw new IllegalStateException("Unexpected vote lookup result");
            }
            var row = rows.get(index);
            if (!document.required("found").asBoolean()) {
                missing.add(row);
                continue;
            }
            var saved = document.required("_source");
            // 같은 판매명이 새 상품에 쓰일 수 있어 판정과 이유만 재사용하고 상품 ID는 현재 것을 쓴다.
            votes.add(vote(row, reference, saved.required("decision").asText(), saved.required("reason").asText()));
        }
        votes.addAll(judgeMissing(missing, reference));
        return votes;
    }

    private List<Vote> judgeMissing(List<IngredientEvidence> missing, IngredientEvidence reference) {
        if (missing.isEmpty()) {
            return List.of();
        }
        if (missing.size() <= MODEL_BATCH_SIZE) {
            return judgeAndSave(missing, reference);
        }
        // 저장된 답이 없는 문구만 나눠서 동시에 묻는다. 한 묶음이라도 실패하면 사전 갱신을 중단한다.
        var tasks = new ArrayList<Callable<List<Vote>>>();
        for (int i = 0; i < missing.size(); i += MODEL_BATCH_SIZE) {
            var batch = missing.subList(i, Math.min(missing.size(), i + MODEL_BATCH_SIZE));
            tasks.add(() -> judgeAndSave(batch, reference));
        }
        var results = new ArrayList<Vote>();
        try (var pool = Executors.newFixedThreadPool(Math.min(MAX_PARALLEL_CALLS, tasks.size()))) {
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

    private List<Vote> judgeAndSave(List<IngredientEvidence> batch, IngredientEvidence reference) {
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
        saveVotes(writes);
        if (!missing.isEmpty()) {
            if (batch.size() == 1) {
                throw new IllegalStateException("Invalid verdict for " + batch.getFirst().sourceId());
            }
            // 저장한 답은 다시 묻지 않는다. 답이 빠진 문구는 한 번에 묻는 수를 절반씩 줄여 다시 확인한다.
            int chunk = (batch.size() + 1) / 2;
            for (int i = 0; i < missing.size(); i += chunk) {
                result.addAll(judgeAndSave(missing.subList(i, Math.min(missing.size(), i + chunk)), reference));
            }
        }
        return result;
    }

    /** 응답을 받아도 일부 판정은 저장에 실패할 수 있다. 하나라도 실패하면 사전 갱신을 중단한다. */
    private void saveVotes(StringBuilder writes) {
        if (writes.isEmpty()) {
            return;
        }
        var response = store.request("POST", "/ingredient-alias/_bulk", writes.toString());
        if (response.required("errors").asBoolean()) {
            throw new IllegalStateException("Incomplete vote persistence");
        }
    }

    private static Vote vote(IngredientEvidence row, IngredientEvidence reference, String decision, String reason) {
        return new Vote(row.name(), row.sourceId(), row.text(), row.quote(), reference.sourceId(), decision, reason);
    }

    private String cachePath(String task, Object input) {
        return "/ingredient-alias/_doc/judgment-" + IngredientEvidence.digest(json,
            List.of("ingredient-delta-v1", "gpt-6-luna", task, input));
    }

    private Map<String, Verdict> judgeBatch(IngredientEvidence reference, List<IngredientEvidence> batch) {
        // 한 상품이나 레시피에 인용 문구가 여러 개일 수 있어 문서 ID 대신 이번 요청에서의 순번으로 답을 찾는다.
        var occurrences = new ArrayList<IngredientEvidence>();
        for (var row : batch) {
            occurrences.add(new IngredientEvidence(row.name(), Integer.toString(occurrences.size()), row.quote(),
                row.text(), row.form(), row.context(), row.step()));
        }
        var prompt = IngredientPrompts.JUDGE_ALIAS_EVIDENCE
            + json.valueToTree(Map.of("reference", reference, "occurrences", occurrences));
        var answer = model.call(LlmCallKind.BATCH, prompt, Verdicts.class).orElseThrow().verdicts();
        return uniqueVerdicts(answer);
    }

    private static Map<String, Verdict> uniqueVerdicts(List<Verdict> answers) {
        var valid = new LinkedHashMap<String, Verdict>();
        if (answers == null) {
            return valid;
        }
        var seen = new HashSet<String>();
        for (var answer : answers) {
            if (answer == null || answer.sourceId() == null) {
                continue;
            }
            // 같은 순번에 답이 둘 이상이면 어느 답을 쓸지 알 수 없어 첫 답도 버린다.
            if (!seen.add(answer.sourceId())) {
                valid.remove(answer.sourceId());
                continue;
            }
            if (hasDecisionAndReason(answer)) {
                valid.put(answer.sourceId(), answer);
            }
        }
        return valid;
    }

    private static boolean hasDecisionAndReason(Verdict answer) {
        // 판단 보류(DEFER)도 모델이 내린 답이므로 응답 누락처럼 다시 요청하지 않는다.
        return answer.decision() != null && List.of("SAME", "DIFFERENT", "DEFER").contains(answer.decision())
            && answer.reason() != null && !answer.reason().isBlank();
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
