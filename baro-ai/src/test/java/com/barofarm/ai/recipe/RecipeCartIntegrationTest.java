package com.barofarm.ai.recipe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.barofarm.ai.AiApplication;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.RecipeRecommendReason;
import com.barofarm.ai.recipe.exception.RecipeErrorCode;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.utility.DockerImageName;

class RecipeCartIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PATH = "/api/v1/recommendations/recipes/{userId}";
    private static ElasticsearchContainer elastic;
    private static HttpServer upstream;
    private static ConfigurableApplicationContext context;
    private static MockMvc mvc;
    private static final Map<UUID, List<Map<String, Object>>> CARTS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final AtomicBoolean CART_ACCESSED = new AtomicBoolean();
    private static final AtomicBoolean MODEL_ACCESSED = new AtomicBoolean();
    private static final AtomicInteger CART_READS = new AtomicInteger();
    private final UUID user = UUID.randomUUID();
    private final UUID item = UUID.randomUUID();
    private final UUID product = UUID.randomUUID();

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
        upstream.createContext("/api/v1/carts", exchange -> {
            CART_ACCESSED.set(true);
            CART_READS.incrementAndGet();
            String header = exchange.getRequestHeaders().getFirst("X-User-Id");
            var items = header == null ? null : CARTS.get(UUID.fromString(header));
            if (items == null || !"GET".equals(exchange.getRequestMethod())) {
                send(exchange, 503, Map.of("status", 503));
                return;
            }
            send(exchange, 200, Map.of("status", 200, "data", Map.of("items", items)));
        });
        upstream.createContext("/v1", exchange -> {
            MODEL_ACCESSED.set(true);
            send(exchange, 400, Map.of());
        });
        upstream.start();
        String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
        context = new SpringApplicationBuilder(AiApplication.class).web(WebApplicationType.SERVLET).profiles("prod")
            .run("--server.port=0", "--spring.elasticsearch.uris=http://" + elastic.getHttpHostAddress(),
                "--spring.kafka.bootstrap-servers=127.0.0.1:1",
                "--spring.kafka.listener.auto-startup=false", "--baro.ai.admin-token=test",
                "--spring.ai.openai.base-url=" + url, "--OPENAI_API_KEY=test-openai-key",
                "--SHOPPING_SERVICE_URL=" + url, "--baro.recipe.ingredient-alias.enabled=false");
        mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).build();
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

    @Test
    @DisplayName("사용자 헤더가 없거나 UUID가 잘못되면 쇼핑 조회 전에 400으로 거절한다")
    void invalidIdentity() throws Exception {
        CART_ACCESSED.set(false);
        mvc.perform(post(PATH, user).contentType("application/json").content(QUERY))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        mvc.perform(post(PATH, user).header("X-User-Id", "invalid").contentType("application/json")
                .content(QUERY))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        assertThat(CART_ACCESSED).isFalse();
    }

    @Test
    @DisplayName("다른 사용자의 경로를 요청하면 쇼핑 조회 전에 403으로 거절한다")
    void anotherUser() throws Exception {
        CART_ACCESSED.set(false);
        mvc.perform(post(PATH, UUID.randomUUID()).header("X-User-Id", user).contentType("application/json")
                .content(QUERY))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.status").value(RecipeErrorCode.USER_MISMATCH.getStatus().value()));
        assertThat(CART_ACCESSED).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"query\":123}", "{\"query\":true}", "{\"query\":3.14}", "{\"query\":false}",
        "", "null", "{}", "{\"query\":null}", "{\"query\":\"\"}", "{\"query\":\"   \"}",
        "{\"query\":\"추천해 줘\",\"selectedItemIds\":[]}", "{\"query\":\"추천해 줘\",\"selectedItemIds\":null}",
        "{\"query\":\"추천해 줘\",\"selectedItemIds\":[\"00000000-0000-0000-0000-000000000001\"]}"})
    @DisplayName("발화가 문자열이 아니거나 비어 있거나 구형 선택 필드가 있으면 쇼핑과 모델 호출 전에 400으로 거절한다")
    void invalidRequest(String body) throws Exception {
        CART_ACCESSED.set(false);
        MODEL_ACCESSED.set(false);
        mvc.perform(request(body)).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.status").value(400)).andExpect(jsonPath("$.message").isNotEmpty());
        assertThat(CART_ACCESSED).isFalse();
        assertThat(MODEL_ACCESSED).isFalse();
    }

    @Test
    @DisplayName("같은 발화로 다시 요청하면 매번 최신 장바구니를 한 번씩 읽고 미식별 항목 ID를 갱신한다")
    void latestCart() throws Exception {
        CART_READS.set(0);
        CARTS.put(user, List.of());
        mvc.perform(request(QUERY)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.reason").value(RecipeRecommendReason.EMPTY_CART.name()));
        assertThat(CART_READS.get()).isEqualTo(1);
        for (UUID current : List.of(item, UUID.randomUUID())) {
            CARTS.put(user, List.of(row(current, product)));
            mvc.perform(request(QUERY)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason").value(RecipeRecommendReason.NO_IDENTIFIED_INGREDIENT.name()))
                .andExpect(jsonPath("$.data.unknownItemIds").value(contains(current.toString())))
                .andExpect(jsonPath("$.data.cartUsed").isArray())
                .andExpect(jsonPath("$.data.cartUnused").isArray())
                .andExpect(jsonPath("$.data.selectedUsed").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.selectedUnused").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.selectedUnknownItemIds").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.otherOwnedUsed").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.source").isEmpty())
                .andExpect(jsonPath("$.data.missingRecommendations").isEmpty());
        }
        assertThat(CART_READS.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("장바구니에 계란과 감자가 있으면 계란과 달걀을 함께 적은 요리보다 달걀과 감자를 쓰는 요리가 앞선다")
    void countsIngredientsRatherThanNames() throws Exception {
        // 두 요리의 점수가 같다면 ID 순으로 a가 먼저 나온다. b가 앞서야 두 종류를 쓴 요리가 우선된 것이다.
        var recipes = List.of(
            recipe("egg-a", List.of("계란", "달걀", "소금"), List.of()),
            recipe("egg-b", List.of("달걀", "감자", "소금"), List.of()));
        mvc.perform(post("/api/v1/search/admin/ingredients/recipes").header("X-Admin-Token", "test")
            .contentType("application/json").content(JSON.writeValueAsString(recipes))).andExpect(status().isOk());
        var aliases = new IngredientAliases(1, List.of(List.of("계란", "달걀")));

        var result = context.getBean(RecipeRepository.class).searchPublic(
            List.of("계란", "감자"), List.of(), List.of("소금"), aliases);

        assertThat(result).extracting(RecipeDocument::recipeId).containsExactly("egg-b", "egg-a");
    }

    @Test
    @DisplayName("공공 원문에서 보유 그룹 수와 ID 순으로 세 편을 고르고 필수 누락과 단계 속 제외 동의어를 거른다")
    void cartGroupRanking() throws Exception {
        var recipes = List.of(
            recipe("a", List.of("양파"), List.of()),
            recipe("b", List.of("감자", "양파"), List.of("달걀", "국물")),
            recipe("c", List.of("감자", "양파", "달걀"), List.of()),
            recipe("d", List.of("감자"), List.of("양파")),
            recipe("h", List.of("감자", "양파"), List.of("국물")),
            recipe("g", List.of("감자", "양파"), List.of()),
            recipe("f", List.of("소고기", "양파"), List.of()),
            recipe("z", List.of("감자", "소고기", "양파"), List.of()));
        mvc.perform(post("/api/v1/search/admin/ingredients/recipes").header("X-Admin-Token", "test")
            .contentType("application/json").content(JSON.writeValueAsString(recipes))).andExpect(status().isOk());
        var store = context.getBean(IngredientAliasRepository.class);
        store.request("PUT", "/recipe-user/_doc/USER:0?refresh=true",
            recipe("USER:0", List.of("감자", "소고기", "양파"), List.of()));
        var aliases = new IngredientAliases(1, List.of(List.of("계란", "달걀")));
        var result = context.getBean(RecipeRepository.class).searchPublic(
            List.of("감자", "감자", "소고기"), List.of("계란"), List.of("양파"), aliases);
        assertThat(result).extracting(RecipeDocument::recipeId).containsExactly("z", "f", "g");
        var preferred = context.getBean(RecipeRepository.class).searchPublic(
            List.of("감자", "소고기"), List.of("계란"), List.of("양파"), aliases, "국물");
        assertThat(preferred).extracting(RecipeDocument::recipeId).containsExactly("h", "z", "f");
    }

    @Test
    @DisplayName("단일 추천으로 전환하면 기존 자동 추천 GET은 404 또는 405를 반환한다")
    void automaticRecommendationIsRetired() throws Exception {
        CARTS.put(user, List.of());
        var response = mvc.perform(get(PATH, user).header("X-User-Id", user)).andReturn().getResponse();
        assertThat(response.getStatus()).isIn(404, 405);
    }

    @Test
    @DisplayName("기존 대화 경로로 발화를 보내면 404를 반환한다")
    void chatIsRetired() throws Exception {
        CARTS.put(user, List.of());
        mvc.perform(post(PATH + "/chat", user).header("X-User-Id", user).contentType("application/json")
            .content("""
                {"messages":["감자 요리 추천해 줘"]}
                """)).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("기존 사용자 레시피 등록 경로로 원문을 보내면 404를 반환한다")
    void userRegistrationIsRetired() throws Exception {
        mvc.perform(post("/api/v1/recipes").header("X-User-Id", user).contentType("application/json")
            .content("""
                {"title":"감자찜","ingredientsText":"감자 1개","steps":["감자를 찐다."]}
                """)).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("OpenAPI에는 단일 추천 POST가 남고 기존 자동 추천과 대화와 사용자 등록은 사라진다")
    void documentsOnlySingleTurnRecommendation() throws Exception {
        var response = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn().getResponse();
        var document = JSON.readTree(response.getContentAsByteArray());
        var paths = document.required("paths");
        var schema = document.at("/components/schemas/RecipeRequest");
        assertThat(schema.at("/properties/query/type").asText()).isEqualTo("string");
        assertThat(schema.required("properties").has("selectedItemIds")).isFalse();
        assertThat(JSON.treeToValue(schema.required("required"), String[].class)).containsExactly("query");
        assertThat(paths.required(PATH).has("post")).isTrue();
        assertThat(paths.required(PATH).has("get")).isFalse();
        assertThat(paths.path(PATH + "/chat").has("post")).isFalse();
        assertThat(paths.path("/api/v1/recipes").has("post")).isFalse();
    }

    @Test
    @DisplayName("OpenAPI가 철회 접수 성공과 잘못된 입력, 저장 미확인을 구분한다")
    void documentsWithdrawalResponses() throws Exception {
        var response = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn().getResponse();
        var operation = JSON.readTree(response.getContentAsByteArray()).required("paths")
            .required("/api/v1/search/admin/ingredients/withdraw").required("post");
        var responses = operation.required("responses");
        assertThat(responses.required("200").path("content").isEmpty()).isFalse();
        assertThat(responses.required("400").path("description").asText()).isNotBlank();
        assertThat(responses.required("503").path("description").asText()).contains("저장");
    }

    private RecipeDocument recipe(String id, List<String> ingredients, List<String> steps) {
        var evidence = ingredients.stream().map(key -> new RecipeDocument.Evidence(key, key, "INGREDIENT")).toList();
        var stepEvidence = steps.stream().map(key -> new RecipeDocument.StepEvidence(1, key, key)).toList();
        return new RecipeDocument(id, "볶음 " + id, String.join(", ", ingredients),
            List.of(String.join(" ", steps) + " 재료를 볶는다."), "local", "시험",
            id.startsWith("USER:") ? "USER" : "mfds", "abc", 1, null, null, "recipe-ko-v3",
            ingredients, steps, evidence, stepEvidence);
    }

    private Map<String, Object> row(UUID itemId, UUID productId) {
        return Map.of("itemId", itemId, "productId", productId, "quantity", 1);
    }

    private static final String QUERY = "{\"query\":\"요리 추천해 줘\"}";

    private MockHttpServletRequestBuilder request(String body) {
        return post(PATH, user).header("X-User-Id", user).contentType("application/json").content(body);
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
