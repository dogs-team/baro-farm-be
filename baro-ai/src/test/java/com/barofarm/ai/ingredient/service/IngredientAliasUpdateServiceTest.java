package com.barofarm.ai.ingredient.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.barofarm.ai.common.exception.GlobalExceptionHandler;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.controller.IngredientAdminController;
import com.barofarm.ai.ingredient.dto.IngredientEvidence;
import com.barofarm.ai.ingredient.dto.Review;
import com.barofarm.ai.ingredient.listener.AliasChangeListener;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.apache.http.HttpHost;
import org.awaitility.Awaitility;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.utility.DockerImageName;

class IngredientAliasUpdateServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CURRENT = "/ingredient-alias/_doc/current";
    private static final String RECIPE = "egg-dish";
    private static ElasticsearchContainer elastic;
    private static RestClient client;


    @BeforeAll
    static void start() throws Exception {
        String image = new ImageFromDockerfile("baro-ai-es-nori-test", false)
            .withDockerfile(Path.of("docker/local/Dockerfile.es-nori")).get();
        elastic = new ElasticsearchContainer(DockerImageName.parse(image)
            .asCompatibleSubstituteFor("docker.elastic.co/elasticsearch/elasticsearch"))
            .withEnv("xpack.security.enabled", "false")
            .withEnv("discovery.type", "single-node")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
            .withStartupTimeout(Duration.ofMinutes(3));
        elastic.start();
        client = RestClient.builder(HttpHost.create(elastic.getHttpHostAddress())).build();
        call("PUT", "/ingredient-alias", Map.of("mappings", Map.of("dynamic", false)));
    }

    @AfterAll
    static void stop() throws Exception {
        if (client != null) {
            client.close();
        }
        if (elastic != null) {
            elastic.stop();
        }
    }

    @Test
    @DisplayName("초기 게시 후 상품·원문이 추가·수정·삭제되면 남아 있는 양쪽 근거로만 그룹을 유지한다")
    void changesAfterBootstrapUseExistingEvidenceAndSurviveRestart() throws Exception {
        publishRecipe("recipes-v1", null, "달걀");
        call("PUT", "/product", Map.of());
        call("PUT", "/ingredient-alias-pending", Map.of("mappings", Map.of("dynamic", false)));
        var store = new IngredientAliasRepository(client, JSON);
        var signal = new AliasChangeSignal();
        var changes = new ProductAliasChanges(store, signal);
        var judgments = mock(IngredientAiService.class);
        when(judgments.suggest(anyString(), anyList())).thenAnswer(answer ->
            switch (answer.<String>getArgument(0)) {
                case "달걀" -> List.of("계란");
                case "계란" -> List.of("달걀");
                default -> List.of();
            });
        when(judgments.verify(anyList(), anyList())).thenReturn(new IngredientAiService.Decision(true, List.of()));
        var idle = new IngredientAliasUpdateService(store, judgments);
        var statsPath = "/product,recipe/_stats/get,search?filter_path=_all.total.get.total,_all.total.search.query_total";
        idle.runOnce();
        org.mockito.Mockito.clearInvocations(judgments);
        var beforeIdle = call("GET", statsPath, null);
        idle.runOnce();
        idle.runOnce();
        assertThat(call("GET", statsPath, null)).isEqualTo(beforeIdle);
        verifyNoInteractions(judgments);
        var first = addEgg("계란 10구");
        changes.record(List.of(first));
        // 이전 앱의 작업이 ES에 남은 상태에서 새 앱이 처리한다.
        var worker = new IngredientAliasUpdateService(new IngredientAliasRepository(client, JSON), judgments);
        var serving = new PublishedIngredientAliases(client, JSON, true);
        var listener = new AliasChangeListener(signal, worker, serving);
        UUID second;
        listener.start();
        try {
            Awaitility.await().ignoreExceptions().atMost(Duration.ofSeconds(15))
                .until(() -> serving.get().matches("계란", "달걀"));
            long before = serving.get().version();
            second = addEgg("계란 6구");
            changes.record(List.of(second));
            Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> serving.get().version() > before);
        } finally {
            listener.stop();
        }
        var expected = List.of("product/" + first + "|계란", "product/" + second + "|계란",
            "recipe/" + RECIPE + "|달걀 1개");
        assertEggEvidence(expected);

        var admin = new IngredientAdminController("test", new IngredientAdminService(store, signal, true),
            new RecipePublishService(store, signal));
        when(judgments.verify(anyList(), anyList())).thenReturn(new IngredientAiService.Decision(false, List.of()));
        var another = addEgg("계란 4구");
        changes.record(List.of(another));
        settle(worker);
        var pending = admin.reviews("test").data().properties().iterator().next();
        String revision = pending.getValue().required("revision").asText();
        String pair = pending.getKey();
        var mvc = MockMvcBuilders.standaloneSetup(admin).setControllerAdvice(new GlobalExceptionHandler())
            .addPlaceholderValue("api.v1", "/api/v1").build();
        String route = "/api/v1/search/admin/ingredients/reviews/{id}";
        mvc.perform(post(route, pair).header("X-Admin-Token", "test").contentType("application/json")
            .content(JSON.writeValueAsString(Map.of("revision", "stale", "decision", "APPROVE"))))
            .andExpect(status().isConflict());
        mvc.perform(post(route, pair).header("X-Admin-Token", "test").contentType("application/json")
            .content(JSON.writeValueAsString(Map.of("revision", revision, "decision", "MAYBE"))))
            .andExpect(status().isBadRequest());
        var approve = new Review(revision, "APPROVE");
        admin.review("test", pair, approve);
        assertThatThrownBy(() -> admin.review("test", pair, new Review(revision, "REJECT")))
            .isInstanceOf(com.barofarm.exception.CustomException.class);
        settle(worker);
        assertEggGroup();
        assertThat(admin.reviews("test").data().required(pair).required("status").asText()).isEqualTo("APPROVE");
        call("DELETE", "/product/_doc/" + another, null);
        changes.record(List.of(another));
        settle(worker);
        assertEmptyGroups();
        assertThatThrownBy(() -> admin.review("test", pair, approve))
            .isInstanceOf(com.barofarm.exception.CustomException.class);
        String refreshed = admin.reviews("test").data().required(pair).required("revision").asText();
        admin.review("test", pair, new Review(refreshed, "REJECT"));
        settle(worker);
        assertEmptyGroups();
        assertThat(admin.reviews("test").data().required(pair).required("status").asText()).isEqualTo("REJECT");
        when(judgments.verify(anyList(), anyList())).thenReturn(new IngredientAiService.Decision(true, List.of()));
        var temporary = addEgg("계란 2구");
        changes.record(List.of(temporary));
        settle(worker);
        call("DELETE", "/product/_doc/" + temporary, null);
        changes.record(List.of(temporary));
        settle(worker);
        assertEggEvidence(expected);

        // Reopen an older dictionary containing just one representative SKU.
        var legacy = (ObjectNode) call("GET", CURRENT, null).required("_source");
        ((ObjectNode) legacy.required("delta")).put("schema", 1);
        ((ObjectNode) legacy.required("groups").get(0)).withArray("evidence")
            .removeIf(row -> row.required("sourceId").asText().equals("product/" + second));
        call("PUT", CURRENT, legacy);
        settle(new IngredientAliasUpdateService(store, judgments));
        assertEggEvidence(expected);
        assertThat(call("GET", CURRENT, null).at("/_source/delta/schema").asInt()).isEqualTo(3);
        long version = call("GET", CURRENT, null).path("_source").path("version").asLong();
        changes.record(List.of(second));
        settle(worker);
        assertEggGroup();
        assertThat(call("GET", CURRENT, null).path("_source").path("version").asLong()).isEqualTo(version);
        call("DELETE", "/product/_doc/" + first, null);
        changes.record(List.of(first));
        settle(worker);
        assertEggGroup();
        assertEggEvidence(List.of("product/" + second + "|계란", "recipe/" + RECIPE + "|달걀 1개"));
        store.beginDeletions(Map.of(second.toString(), UUID.randomUUID().toString()));
        settle(worker); // A wake before deletion must preserve the intent.
        assertEggGroup();
        call("DELETE", "/product/_doc/" + second, null);
        // The writer crashed after ES deletion, before recording or signalling completion.
        settle(new IngredientAliasUpdateService(new IngredientAliasRepository(client, JSON), judgments));
        assertEmptyGroups();

        // 늦게 들어온 레시피가 앞서 등록된 실제 SKU의 재료명과 다시 만난다.
        publishRecipe("recipes-v2", "recipes-v1", null);
        settle(worker);
        // A direct import or a partially completed bulk write can omit the notification.
        addEgg("계란 12구");
        settle(worker);
        assertEmptyGroups();
        Awaitility.await().atMost(Duration.ofSeconds(12)).untilAsserted(() -> {
            worker.runOnce();
            var hashes = call("GET", CURRENT, null).path("_source").path("delta").path("productHashes");
            assertThat(hashes.size()).isOne();
        });
        publishRecipe("recipes-v3", "recipes-v2", "달걀");
        settle(worker);
        assertEggGroup();
        publishRecipe("recipes-v4", "recipes-v3", "두부");
        settle(worker);
        assertEmptyGroups();
        publishRecipe("recipes-v5", "recipes-v4", "달걀");
        settle(worker);
        assertEggGroup();
        call("POST", "/ingredient-alias-pending/_doc", Map.of("withdraw", List.of("계란", "달걀")));
        settle(worker);
        assertEmptyGroups();
        changes.record(List.of(addEgg("계란 3구")));
        settle(worker);
        assertEmptyGroups();
        publishRecipe("recipes-v6", "recipes-v5", null);
        settle(worker);
        assertEmptyGroups();
        var publisher = new RecipePublishService(store, signal);
        var doc = JSON.createObjectNode();
        Map.of("recipeId", "example", "title", "달걀찜", "ingredientsText", "달걀 1개", "sourceUrl", "local",
            "sourceKind", "test", "sourceHash", "abc", "sourceCredit", "시험", "normalizationVersion", "recipe-ko-v3")
            .forEach(doc::put);
        doc.put("sourceRow", 1);
        doc.putArray("steps").add("달걀을 익힌다.");
        doc.putArray("ingredientKeys").add("달걀");
        doc.putArray("ingredientEvidence").addObject().put("key", "달걀").put("quote", "달걀 1개").put("form", "INGREDIENT");
        doc.putArray("stepIngredientKeys");
        doc.putArray("stepIngredientEvidence");
        String published = publisher.publish(List.of(doc));
        assertThat(publisher.publish(List.of(doc))).isEqualTo(published);
        assertThat(store.activeRecipe()).isEqualTo(published);
        assertThat(store.manifest(published).required("example").asText())
            .isEqualTo(RecipePublishService.evidenceHash(JSON, doc));
        assertThatThrownBy(() -> publisher.publish(List.of(doc.deepCopy().put("ingredientsText", ""))))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> publisher.publish(List.of(doc.deepCopy().put("unexpected", "strict mapping"))))
            .isInstanceOf(IllegalStateException.class);
        assertThat(store.activeRecipe()).isEqualTo(published);
        settle(worker);

        // 알림 전에 종료해도 다음 실행에서 사용자가 작성한 글을 찾아 공용 사전에 반영한다.
        var userRecipe = doc.deepCopy().put("recipeId", "USER:first").put("sourceKind", "USER");
        call("PUT", "/recipe-user/_doc/USER:first?refresh=true", userRecipe);
        var restarted = new IngredientAliasUpdateService(store, judgments);
        settle(restarted);
        assertUserRecipeSource("USER:first");
        call("PUT", "/recipe-user/_doc/USER:second?refresh=true", userRecipe.put("recipeId", "USER:second"));
        publisher.publish(List.of(doc.deepCopy().put("recipeId", "replacement")));
        settle(restarted);
        assertUserRecipeSource("USER:first");
        assertUserRecipeSource("USER:second");
        assertThat(restarted.runOnce()).isFalse();
        assertThatThrownBy(() -> publisher.publish(List.of(userRecipe))).isInstanceOf(IllegalArgumentException.class);
    }

    private static void assertUserRecipeSource(String id) throws Exception {
        var sources = call("GET", CURRENT, null).at("/_source/delta/sourceNames");
        assertThat(sources.path("recipe/" + id).path(0).asText()).isEqualTo("달걀");
    }

    @Test
    @DisplayName("판매명 7개 중 5개가 동일하면 보류 판매명의 중복 상품이 있어도 게시한다")
    void fiveOfSevenDistinctTitlesPublish() {
        assertQuorum("찬성다섯", 5, 6, true);
    }

    @Test
    @DisplayName("판매명 7개 중 4개가 동일하면 찬성 판매명의 중복 상품이 있어도 검토 목록에 남긴다")
    void fourOfSevenDistinctTitlesRequireReview() {
        assertQuorum("찬성넷", 4, 0, false);
    }

    private static void assertQuorum(String prefix, int same, int duplicate, boolean publish) {
        var recipe = new IngredientEvidence("달걀", "recipe/" + prefix, "달걀 1개", "달걀 1개", "INGREDIENT", "재료표", 0);
        var titles = new ArrayList<IngredientEvidence>();
        var decisions = new HashMap<String, String>();
        for (int i = 0; i < 7; i++) {
            String title = prefix + " 계란 " + i + "구";
            titles.add(productEvidence(prefix + i, title));
            decisions.put(title, i < same ? "SAME" : "DEFER");
        }
        String repeatedTitle = titles.get(duplicate).text();
        for (int i = 0; i < 4; i++) {
            titles.add(productEvidence(prefix + "-duplicate-" + i, repeatedTitle));
        }
        var evidence = Map.of("계란", List.copyOf(titles), "달걀", List.of(recipe));
        var gateway = modelGateway(decisions, new ArrayList<>(), new AtomicBoolean());
        var model = new IngredientAiService(gateway, JSON, new IngredientAliasRepository(client, JSON));
        var proposals = JSON.createObjectNode();
        proposals.putArray("달걀").add("계란");
        var head = JSON.createObjectNode();
        head.putArray("groups");
        head.putArray("withdrawn");

        var groups = new AffectedAliasGroups(JSON, model, evidence::get).rebuild(head, evidence.keySet(), proposals);

        if (publish) {
            assertThat(groups.size()).isOne();
            assertThat(JSON.convertValue(groups.get(0).required("names"), String[].class))
                .containsExactlyInAnyOrder("계란", "달걀");
        } else {
            assertThat(groups.size()).isZero();
            var reviews = head.path("reviewPairs");
            assertThat(reviews.size()).isOne();
            assertThat(JSON.convertValue(reviews.elements().next().required("names"), String[].class))
                .containsExactlyInAnyOrder("계란", "달걀");
        }
    }

    @Test
    @DisplayName("재시작·중복 판매명·새 판매명 판정 실패 후에도 기존 판매명의 성공한 판정을 재사용한다")
    void successfulTitlesSurviveRestartDuplicateAndIncrementalRetry() {
        var left = IntStream.rangeClosed(1, 3).mapToObj(i ->
            productEvidence("reuse-" + i, "재시작 계란 " + i + "판")).toList();
        var right = List.of(new IngredientEvidence("달걀", "recipe/reuse", "달걀 두 알", "달걀 두 알", "INGREDIENT", "재료표", 0));
        var received = new ArrayList<String>();
        var failNext = new AtomicBoolean();
        var gateway = modelGateway(Map.of(), received, failNext);
        new IngredientAiService(gateway, JSON, new IngredientAliasRepository(client, JSON)).verify(left, right);
        var restarted = new IngredientAiService(gateway, JSON, new IngredientAliasRepository(client, JSON));
        restarted.verify(left, right);
        var expanded = new ArrayList<>(left);
        expanded.add(productEvidence("reuse-duplicate", "재시작 계란 1판"));
        restarted.verify(expanded, right);
        expanded.add(productEvidence("reuse-new", "재시작 계란 4판"));
        failNext.set(true);
        assertThatThrownBy(() -> restarted.verify(expanded, right)).isInstanceOf(NoSuchElementException.class);

        new IngredientAiService(gateway, JSON, new IngredientAliasRepository(client, JSON)).verify(expanded, right);

        assertThat(received).containsExactlyInAnyOrder("재시작 계란 1판", "재시작 계란 2판", "재시작 계란 3판", "재시작 계란 4판");
    }

    @Test
    void preservesReferenceWhenOtherSideGainsAnEarlierProduct() {
        var left = List.of(productEvidence("keep-1", "기준유지 계란 1판"), productEvidence("keep-2", "기준유지 계란 2판"));
        var later = new IngredientEvidence("달걀", "product/late", "하", "하 달걀", "INGREDIENT", "알류", 0);
        var earlier = new IngredientEvidence("달걀", "product/early", "가", "가 달걀", "INGREDIENT", "알류", 0);
        var received = new ArrayList<String>();
        var model = new IngredientAiService(modelGateway(Map.of(), received, new AtomicBoolean()),
            JSON, new IngredientAliasRepository(client, JSON));
        assertThat(model.verify(left, List.of(later)).accepted()).isTrue();
        received.clear();
        assertThat(model.verify(left, List.of(earlier, later)).accepted()).isTrue();
        assertThat(received).hasSize(1);
    }

    @Test
    void completedParallelBatchesSurviveFailureOfAnotherBatch() {
        var titles = IntStream.range(0, 14).mapToObj(i -> productEvidence("parallel-" + i,
            "병렬 시험 계란 %02d".formatted(i))).toList();
        var recipe = List.of(new IngredientEvidence("달걀", "recipe/parallel", "달걀", "달걀", "INGREDIENT", "재료표", 0));
        var gateway = mock(LlmGateway.class);
        var fail = new AtomicBoolean(true);
        var seen = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        when(gateway.call(any(), anyString(), eq(IngredientAiService.Verdicts.class))).thenAnswer(call -> {
            String prompt = call.getArgument(1);
            var batch = JSON.readTree(prompt.substring(prompt.lastIndexOf('\n') + 1)).required("occurrences");
            if (batch.size() == 2 && fail.getAndSet(false)) {
                return Optional.empty();
            }
            var votes = new ArrayList<IngredientAiService.Verdict>();
            for (var doc : batch) {
                seen.add(doc.required("text").asText());
                votes.add(new IngredientAiService.Verdict("SAME", doc.required("sourceId").asText(),
                    "동일"));
            }
            return Optional.of(new IngredientAiService.Verdicts(votes));
        });
        var model = new IngredientAiService(gateway, JSON, new IngredientAliasRepository(client, JSON));
        assertThatThrownBy(() -> model.verify(titles, recipe)).isInstanceOf(NoSuchElementException.class);
        assertThat(seen).hasSize(12);
        assertThat(model.verify(titles, recipe).accepted()).isTrue();
        assertThat(seen).containsExactlyInAnyOrderElementsOf(titles.stream().map(IngredientEvidence::text).toList());
    }

    @Test
    void retriesOnlyUnidentifiedSalesNames() {
        var titles = List.of(productEvidence("malformed-1", "응답 시험 계란 1판"),
            productEvidence("malformed-2", "응답 시험 계란 2판"));
        var recipe = List.of(new IngredientEvidence("달걀", "recipe/retry", "달걀", "달걀", "INGREDIENT", "재료표", 0));
        var gateway = mock(LlmGateway.class);
        var seen = new ArrayList<String>();
        when(gateway.call(any(), anyString(), eq(IngredientAiService.Verdicts.class))).thenAnswer(call -> {
            String prompt = call.getArgument(1);
            var rows = JSON.readTree(prompt.substring(prompt.lastIndexOf('\n') + 1)).required("occurrences");
            rows.forEach(row -> seen.add(row.required("text").asText()));
            return Optional.of(new IngredientAiService.Verdicts(List.of(new IngredientAiService.Verdict("SAME", "0", "동일"))));
        });
        var model = new IngredientAiService(gateway, JSON, new IngredientAliasRepository(client, JSON));
        var decision = model.verify(titles, recipe);
        assertThat(decision.accepted()).isTrue();
        assertThat(decision.votes()).extracting(IngredientAiService.Vote::sourceId)
            .containsExactly("product/malformed-1", "product/malformed-2");
        assertThat(seen).containsExactly("응답 시험 계란 1판", "응답 시험 계란 2판", "응답 시험 계란 2판");
    }

    private static IngredientEvidence productEvidence(String id, String title) {
        return new IngredientEvidence("계란", "product/" + id, title, title, "INGREDIENT", "알류", 0);
    }

    private static LlmGateway modelGateway(Map<String, String> decisions, List<String> received, AtomicBoolean failNext) {
        var gateway = mock(LlmGateway.class);
        when(gateway.call(any(), anyString(), eq(IngredientAiService.Verdicts.class))).thenAnswer(invocation -> {
            if (failNext.getAndSet(false)) {
                return Optional.empty();
            }
            String prompt = invocation.getArgument(1);
            var input = JSON.readTree(prompt.substring(prompt.lastIndexOf('\n') + 1));
            String reference = input.required("reference").required("quote").asText();
            var verdicts = new ArrayList<IngredientAiService.Verdict>();
            for (var occurrence : input.required("occurrences")) {
                String quote = occurrence.required("quote").asText();
                String title = quote.contains("계란") ? quote : reference;
                received.add(title);
                verdicts.add(new IngredientAiService.Verdict(decisions.getOrDefault(title, "SAME"),
                    occurrence.required("sourceId").asText(), "상품과 원문의 인용 비교"));
            }
            return Optional.of(new IngredientAiService.Verdicts(verdicts));
        });
        return gateway;
    }

    @Test
    @DisplayName("신선란의 근거만 보류하면 계란과 달걀을 확정 근거로 등록하고 다른 종과 가공품은 분리한다")
    void publishesConfirmedEggAliasesWhenOneProductIsAmbiguous() {
        var clearEgg = new IngredientEvidence("계란", "product/clear-egg", "계란", "계란 10구", "INGREDIENT", "알류", 0);
        var secondEgg = new IngredientEvidence("계란", "product/second-egg", "계란", "계란 20구", "INGREDIENT", "알류", 0);
        var unclearEgg = new IngredientEvidence("계란", "product/unclear-egg", "신선란", "신선란", "INGREDIENT", "알류", 0);
        var recipeEgg = new IngredientEvidence("달걀", "recipe/egg-soup", "달걀 1개", "달걀 1개", "INGREDIENT", "재료표", 0);
        var quailEgg = new IngredientEvidence("메추리알", "product/quail-egg", "메추리알", "메추리알 10구", "INGREDIENT", "알류", 0);
        var cookie = new IngredientEvidence("달걀과자", "product/egg-cookie", "달걀과자", "달걀과자", "INGREDIENT", "과자", 0);
        var evidence = Map.of("계란", List.of(unclearEgg, clearEgg, secondEgg), "달걀", List.of(recipeEgg),
            "메추리알", List.of(quailEgg), "달걀과자", List.of(cookie));
        var gateway = mock(LlmGateway.class);
        when(gateway.call(any(), anyString(), eq(IngredientAiService.Verdicts.class))).thenAnswer(invocation -> {
            String prompt = invocation.getArgument(1);
            var input = JSON.readTree(prompt.substring(prompt.lastIndexOf('\n') + 1));
            var reference = input.required("reference").required("quote").asText();
            var verdicts = new java.util.ArrayList<IngredientAiService.Verdict>();
            for (var occurrence : input.required("occurrences")) {
                var quote = occurrence.required("quote").asText();
                String decision;
                if (reference.equals("신선란") || quote.equals("신선란")) {
                    decision = "DEFER";
                } else if (List.of("계란", "달걀 1개").containsAll(List.of(reference, quote))) {
                    decision = "SAME";
                } else {
                    decision = "DIFFERENT";
                }
                verdicts.add(new IngredientAiService.Verdict(decision, occurrence.required("sourceId").asText(), "상품과 원문의 인용 비교"));
            }
            return Optional.of(new IngredientAiService.Verdicts(verdicts));
        });
        var model = new IngredientAiService(gateway, JSON, new IngredientAliasRepository(client, JSON));
        var proposals = JSON.createObjectNode();
        proposals.putArray("달걀").add("계란").add("메추리알").add("달걀과자");
        var head = JSON.createObjectNode();
        head.putArray("groups");
        head.putArray("withdrawn");

        var groups = new AffectedAliasGroups(JSON, model, evidence::get).rebuild(head, evidence.keySet(), proposals);

        assertThat(groups.size()).isOne();
        var group = groups.get(0);
        assertThat(JSON.convertValue(group.required("names"), String[].class)).containsExactlyInAnyOrder("계란", "달걀");
        var citations = new java.util.ArrayList<String>();
        group.required("evidence").forEach(row -> citations.add(row.required("sourceId").asText()));
        assertThat(citations).contains("product/clear-egg", "product/second-egg", "recipe/egg-soup");
    }

    private static void settle(IngredientAliasUpdateService worker) throws Exception {
        call("POST", "/_refresh", null);
        worker.runOnce();
    }

    private static void publishRecipe(String index, String old, String key) throws Exception {
        var hashes = key == null ? Map.of() : Map.of(RECIPE, key);
        call("PUT", "/" + index, Map.of("mappings", Map.of("dynamic", false,
            "_meta", Map.of("ingredientAliasHashes", hashes))));
        if (key != null) {
            var quote = key + " 1개";
            call("PUT", "/" + index + "/_doc/" + RECIPE, Map.of("recipeId", RECIPE, "ingredientsText", quote,
                "ingredientEvidence", List.of(Map.of("key", key, "quote", quote, "form", "INGREDIENT")),
                "ingredientKeys", List.of(key), "steps", List.of(), "stepIngredientEvidence", List.of(),
                "stepIngredientKeys", List.of()));
        }
        var add = Map.of("add", Map.of("index", index, "alias", "recipe"));
        var actions = old == null ? List.of(add) : List.of(Map.of("remove", Map.of("index", old, "alias", "recipe")),
            add);
        call("POST", "/_aliases", Map.of("actions", actions));
    }

    private static UUID addEgg(String title) throws Exception {
        var id = UUID.randomUUID();
        call("PUT", "/product/_doc/" + id, Map.of("productId", id, "normalizedIngredientName", "계란",
            "productName", title, "productCategoryName", "달걀·알류",
            "ingredientNormalization", Map.of("key", "계란", "evidence", "계란", "form", "INGREDIENT")));
        return id;
    }

    private static void assertEggGroup() throws Exception {
        var groups = call("GET", CURRENT, null).path("_source").path("groups");
        assertThat(groups.size()).isEqualTo(1);
        var names = groups.get(0).required("names");
        assertThat(List.of(names.get(0).asText(), names.get(1).asText())).containsExactlyInAnyOrder("계란", "달걀");
        assertThat(names.size()).isEqualTo(2);
        var pair = groups.get(0).required("votes").get(0);
        assertThat(pair.has("votes")).isFalse();
        var document = call("GET", "/ingredient-alias/_source/" + pair.required("documentId").asText(), null);
        assertThat(document.required("names")).isEqualTo(pair.required("names"));
        assertThat(document.required("votes").isArray()).isTrue();
    }

    private static void assertEggEvidence(List<String> expected) throws Exception {
        var rows = call("GET", CURRENT, null).path("_source").required("groups").get(0).required("evidence");
        var actual = new java.util.ArrayList<String>();
        for (var row : rows) {
            actual.add(row.required("sourceId").asText() + "|" + row.required("quote").asText());
        }
        assertThat(actual).containsExactlyInAnyOrderElementsOf(expected);
    }

    private static void assertEmptyGroups() throws Exception {
        assertThat(call("GET", CURRENT, null).path("_source").required("groups").size()).isZero();
    }

    private static JsonNode call(String method, String path, Object payload) throws Exception {
        var request = new Request(method, path);
        if (payload != null) {
            request.setJsonEntity(JSON.writeValueAsString(payload));
        }
        try (var stream = client.performRequest(request).getEntity().getContent()) {
            return JSON.readTree(stream);
        }
    }
}
