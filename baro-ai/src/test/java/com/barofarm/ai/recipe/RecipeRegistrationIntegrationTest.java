package com.barofarm.ai.recipe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.barofarm.ai.AiApplication;
import com.barofarm.ai.ingredient.dto.IngredientEvidence;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.utility.DockerImageName;

class RecipeRegistrationIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID AUTHOR = UUID.randomUUID();
    private static final UUID PRODUCT = UUID.randomUUID();
    private static final String REQUEST = """
        {"title":"감자볶음","ingredientsText":"감자 2개","steps":["감자를 썬다.","소금을 넣고 볶는다."]}
        """;
    private static final String EXTRACTION = """
        {"ingredients":[{"key":"감자","quote":"감자 2개"}],
         "steps":[{"key":"소금","quote":"소금","stepNumber":2}]}
        """;
    private static final AtomicBoolean MODEL_REQUESTED = new AtomicBoolean();
    private static volatile String extraction;
    private static volatile String currentRecipeId;
    private static ElasticsearchContainer elastic;
    private static HttpServer upstream;
    private static ConfigurableApplicationContext context;
    private static MockMvc mvc;
    private static IngredientAliasRepository store;
    private static RecipeRepository recipes;
    private String publicId;

    @BeforeAll
    static void start() throws IOException {
        String image = new ImageFromDockerfile("baro-ai-es-nori-test", false)
            .withDockerfile(Path.of("docker/local/Dockerfile.es-nori")).get();
        elastic = new ElasticsearchContainer(DockerImageName.parse(image)
            .asCompatibleSubstituteFor("docker.elastic.co/elasticsearch/elasticsearch"))
            .withEnv("xpack.security.enabled", "false")
            .withEnv("discovery.type", "single-node")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
            .withStartupTimeout(Duration.ofMinutes(3));
        elastic.start();
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", RecipeRegistrationIntegrationTest::model);
        upstream.createContext("/api/v1/carts", exchange -> send(exchange, 200, Map.of(
            "status", 200, "data", Map.of("items", List.of(Map.of("productId", PRODUCT, "productName", "감자"))))));
        upstream.start();
        String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
        context = new SpringApplicationBuilder(AiApplication.class).web(WebApplicationType.SERVLET).profiles("prod")
            .run("--server.port=0", "--spring.elasticsearch.uris=http://" + elastic.getHttpHostAddress(),
                "--spring.kafka.bootstrap-servers=127.0.0.1:1",
                "--spring.kafka.listener.auto-startup=false", "--baro.ai.admin-token=test",
                "--spring.ai.openai.base-url=" + url, "--OPENAI_API_KEY=test-openai-key",
                "--SHOPPING_SERVICE_URL=" + url, "--baro.recipe.ingredient-alias.enabled=false");
        mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).build();
        store = context.getBean(IngredientAliasRepository.class);
        recipes = context.getBean(RecipeRepository.class);
    }

    @AfterAll
    static void stop() {
        if (context != null) {
            context.close();
        }
        if (upstream != null) {
            upstream.stop(0);
        }
        if (elastic != null) {
            elastic.stop();
        }
    }

    @BeforeEach
    void prepareCatalog() throws Exception {
        var index = context.getBean(ElasticsearchOperations.class).indexOps(IndexCoordinates.of("recipe-user"));
        if (index.exists()) {
            index.refresh();
            store.request("POST", "/recipe-user/_delete_by_query?refresh=true",
                Map.of("query", Map.of("match_all", Map.of())));
        }
        publicId = publish();
        extraction = EXTRACTION;
        currentRecipeId = null;
        MODEL_REQUESTED.set(false);
    }

    @Test
    @DisplayName("OpenAPI에 등록 요청, 사용자 헤더와 오류 응답을 명시한다")
    void describesPublicRegistration() throws Exception {
        var result = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn();
        var api = JSON.readTree(result.getResponse().getContentAsByteArray()).at("/paths/~1api~1v1~1recipes/post");
        assertThat(api.at("/parameters/0/name").asText()).isEqualTo("X-User-Id");
        assertThat(api.at("/parameters/0/required").asBoolean()).isTrue();
        assertThat(api.required("responses").properties()).extracting(Map.Entry::getKey)
            .contains("201", "400", "500", "502");
    }

    @ParameterizedTest(name = "{0}이 비어 있으면 모델 호출 전에 400으로 거절하고 저장하지 않는다")
    @ValueSource(strings = {"title", "ingredientsText", "steps"})
    void rejectsEmptyField(String field) throws Exception {
        var body = JSON.readValue(REQUEST, ObjectNode.class);
        if (field.equals("steps")) {
            body.putArray(field);
        } else {
            body.put(field, " ");
        }
        assertInvalid(post("/api/v1/recipes").header("X-User-Id", AUTHOR).content(body.toString()));
    }

    @Test
    @DisplayName("사용자 헤더가 없으면 모델 호출 전에 400으로 거절하고 저장하지 않는다")
    void rejectsMissingIdentity() throws Exception {
        assertInvalid(post("/api/v1/recipes").content(REQUEST));
    }

    private void assertInvalid(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request.contentType("application/json"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        assertThat(MODEL_REQUESTED).isFalse();
        assertUserCount(0);
    }

    @Test
    @DisplayName("재료표에 없는 인용을 모델이 반환하면 502로 거절하고 저장하지 않는다")
    void rejectsInventedEvidence() throws Exception {
        extraction = EXTRACTION.replace("감자 2개", "감자 3개");
        assertExtractionFailure();
    }

    @Test
    @DisplayName("모델이 503을 반환하면 502로 응답하고 저장하지 않는다")
    void rejectsUnavailableModel() throws Exception {
        extraction = null;
        assertExtractionFailure();
    }

    private void assertExtractionFailure() throws Exception {
        mvc.perform(registration()).andExpect(status().isBadGateway()).andExpect(jsonPath("$.status").value(502));
        assertThat(MODEL_REQUESTED).isTrue();
        assertUserCount(0);
    }

    @Test
    @DisplayName("같은 원문을 두 번 등록하면 서로 다른 ID로 두 글을 보존한다")
    void assignsNewIdForEachRegistration() throws Exception {
        String first = register();
        String second = register();
        assertThat(second).isNotEqualTo(first);
        assertUserCount(2);
        assertThat(recipes.findById(first)).isPresent();
        assertThat(recipes.findById(second)).isPresent();
    }

    @Test
    @DisplayName("사용자 색인에 쓸 수 없으면 5xx로 응답하고 기존 글만 남는다")
    void failsWhenWritesAreBlocked() throws Exception {
        String first = register();
        setWriteBlock(true);
        try {
            mvc.perform(registration()).andExpect(status().is5xxServerError());
        } finally {
            setWriteBlock(false);
        }
        assertUserCount(1);
        assertThat(recipes.findById(first)).isPresent();
    }

    private void setWriteBlock(boolean blocked) {
        store.request("PUT", "/recipe-user/_settings", Map.of("index.blocks.write", blocked));
    }

    @Test
    @DisplayName("한 건을 추가하고 공공데이터를 다시 게시해도 사용자 글의 검색과 ID 조회 결과가 일치한다")
    void preservesRegisteredRecipesAcrossPublication() throws Exception {
        String id = register();
        assertUserCount(1);
        assertCatalog(publicId, id);
        String replacement = publish();
        assertCatalog(replacement, id);
        assertThat(recipes.findById(publicId)).isEmpty();
        assertThat(recipes.search(List.of("감자"), List.of("소금")))
            .extracting(RecipeDocument::recipeId).containsExactly(replacement);
        assertThat(recipes.search(List.of("소금"), List.of())).isEmpty();
    }

    private void assertCatalog(String published, String registered) {
        var matches = recipes.search(List.of("감자"), List.of());
        assertThat(matches).extracting(RecipeDocument::recipeId).containsExactlyInAnyOrder(published, registered);
        var source = recipes.findById(registered).orElseThrow();
        assertThat(matches).contains(source);
        assertThat(source.sourceKind()).isEqualTo("USER");
        assertThat(source.title()).isEqualTo("감자볶음");
        assertThat(source.ingredientsText()).isEqualTo("감자 2개");
        assertThat(source.steps()).containsExactly("감자를 썬다.", "소금을 넣고 볶는다.");
        assertThat(source.ingredientEvidence()).extracting(RecipeDocument.Evidence::quote).containsExactly("감자 2개");
        assertThat(source.stepIngredientEvidence()).containsExactly(new RecipeDocument.StepEvidence(2, "소금", "소금"));
    }

    @Test
    @DisplayName("공공데이터를 다시 게시해도 사전 갱신에서 등록 글의 재료 근거를 읽을 수 있다")
    void dictionaryCanReadRegisteredEvidence() throws Exception {
        String id = register();
        publish();
        var evidence = store.evidence(List.of("recipe/" + id), store.activeRecipe());
        assertThat(evidence.values()).flatExtracting(rows -> rows)
            .filteredOn(row -> row.sourceId().equals("recipe/" + id))
            .extracting(IngredientEvidence::quote).contains("감자 2개");
    }

    @Test
    @DisplayName("다른 사용자가 등록 글에 후속 질문을 하면 작성자 ID를 노출하지 않고 원문을 반환한다")
    void followsUpOnPublicRecipe() throws Exception {
        currentRecipeId = register();
        publish();
        store.request("PUT", "/product/_doc/" + PRODUCT + "?refresh=true", Map.of(
            "productId", PRODUCT, "productName", "감자", "normalizedIngredientName", "감자",
            "productCategoryName", "감자", "status", "ON_SALE", "price", 1000));
        var reader = UUID.randomUUID();
        mvc.perform(get("/api/v1/recommendations/recipes/{userId}", reader).header("X-User-Id", reader))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.reason").value("OK"))
            .andExpect(jsonPath("$.data.source.recipeId").value(currentRecipeId));
        var response = mvc.perform(post("/api/v1/recommendations/recipes/{userId}/chat", reader)
            .header("X-User-Id", reader).contentType("application/json")
            .content(JSON.writeValueAsString(Map.of("messages", List.of("이 요리에는 뭐가 들어가?"),
                "currentRecipeId", currentRecipeId))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.source.recipeId").value(currentRecipeId))
            .andExpect(jsonPath("$.data.source.sourceKind").value("USER"))
            .andReturn().getResponse();
        assertThat(JSON.readTree(response.getContentAsByteArray()).toString()).doesNotContain(AUTHOR.toString());
    }

    @Test
    @DisplayName("단계에 빈 문장이 섞여도 모델을 호출하지 않는다")
    void rejectsBlankStep() throws Exception {
        assertInvalid(registration().content(REQUEST.replace("감자를 썬다.", "  ")));
    }

    private MockHttpServletRequestBuilder registration() {
        return post("/api/v1/recipes").header("X-User-Id", AUTHOR).contentType("application/json").content(REQUEST);
    }

    private String register() throws Exception {
        var result = mvc.perform(registration()).andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value(201)).andExpect(jsonPath("$.data.recipeId").isNotEmpty())
            .andExpect(jsonPath("$.data.ingredientKeys").value(contains("감자")))
            .andExpect(jsonPath("$.data.stepIngredientKeys").value(contains("소금"))).andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray()).at("/data/recipeId").asText();
    }

    private String publish() throws Exception {
        String id = UUID.randomUUID().toString();
        String payload = """
            [{"recipeId":"%s","title":"감자찜","ingredientsText":"감자 1개","steps":["감자를 찐다."],
              "sourceKind":"mfds","sourceUrl":"local","sourceCredit":"시험","sourceHash":"abc","sourceRow":1,
              "normalizationVersion":"recipe-ko-v3","ingredientKeys":["감자"],"stepIngredientKeys":[],
              "ingredientEvidence":[{"key":"감자","quote":"감자 1개","form":"INGREDIENT"}],"stepIngredientEvidence":[]}]
            """.formatted(id);
        mvc.perform(post("/api/v1/search/admin/ingredients/recipes").header("X-Admin-Token", "test")
            .contentType("application/json").content(payload)).andExpect(status().isOk());
        return id;
    }

    private void assertUserCount(int expected) {
        store.request("POST", "/_refresh", null);
        var result = store.request("GET", "/recipe-user/_count?ignore_unavailable=true&allow_no_indices=true", null);
        assertThat(result.required("count").asInt()).isEqualTo(expected);
    }

    private static void model(HttpExchange exchange) throws IOException {
        MODEL_REQUESTED.set(true);
        var request = JSON.readTree(exchange.getRequestBody());
        if (extraction == null) {
            send(exchange, 503, Map.of("error", Map.of("message", "unavailable", "type", "server_error")));
            return;
        }
        String content = extraction;
        var fields = request.at("/response_format/json_schema/schema/properties");
        if (fields.has("intent")) {
            content = """
                {"intent":"CURRENT_RECIPE","items":[],"excludedIngredients":[],"homeIngredients":[],
                  "requiredIngredients":[],"excludedTools":[],"conditionEvidence":[],"purchaseTarget":""}
                """;
        } else if (fields.has("stepNumbers")) {
            content = """
                {"status":"MATCH","recipeId":"%s","stepNumbers":[1],"answer":"감자 2개가 들어갑니다.",
                 "ingredients":[{"sourceText":"감자 2개","cartId":"%s","state":"IN_CART","searchTerm":"",
                   "purchaseFormQuote":""}]}
                """.formatted(currentRecipeId, PRODUCT);
        }
        send(exchange, 200, Map.of("id", "chatcmpl-test", "object", "chat.completion", "created", 1,
            "model", "gpt-6-luna", "choices", List.of(Map.of("index", 0, "finish_reason", "stop",
                "message", Map.of("role", "assistant", "content", content)))));
    }

    private static void send(HttpExchange exchange, int status, Object body) throws IOException {
        try (exchange) {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
