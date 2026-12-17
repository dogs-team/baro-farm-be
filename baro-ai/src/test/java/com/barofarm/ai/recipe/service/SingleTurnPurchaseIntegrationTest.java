package com.barofarm.ai.recipe.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.barofarm.ai.AiApplication;
import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.barofarm.ai.recipe.client.CartClient;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.CartInfo;
import com.barofarm.ai.recipe.dto.CartItemInfo;
import com.barofarm.ai.recipe.dto.RecipeRecommendReason;
import com.barofarm.ai.recipe.dto.RecipeRequest;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.barofarm.ai.recipe.schema.RecipeChoice.Status;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import com.barofarm.ai.recipe.schema.SourceSelection;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.service.ProductSearchService;
import com.barofarm.dto.ResponseDto;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.utility.DockerImageName;

class SingleTurnPurchaseIntegrationTest {
    private static ElasticsearchContainer elastic;
    private static ConfigurableApplicationContext context;
    private static final UUID POTATO = UUID.randomUUID();
    private static final UUID ONION = UUID.randomUUID();

    @BeforeAll
    static void start() {
        String image = new ImageFromDockerfile("baro-ai-es-nori-test", false)
            .withDockerfile(Path.of("docker/local/Dockerfile.es-nori")).get();
        elastic = new ElasticsearchContainer(DockerImageName.parse(image)
            .asCompatibleSubstituteFor("docker.elastic.co/elasticsearch/elasticsearch"))
            .withEnv("xpack.security.enabled", "false")
            .withEnv("discovery.type", "single-node")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
            .withStartupTimeout(Duration.ofMinutes(3));
        elastic.start();
        String url = "http://127.0.0.1:1";
        context = new SpringApplicationBuilder(AiApplication.class).web(WebApplicationType.SERVLET).profiles("prod")
            .run("--server.port=0", "--spring.elasticsearch.uris=http://" + elastic.getHttpHostAddress(),
                "--spring.kafka.bootstrap-servers=127.0.0.1:1",
                "--spring.kafka.listener.auto-startup=false", "--baro.ai.admin-token=test",
                "--spring.ai.openai.base-url=" + url, "--OPENAI_API_KEY=test-openai-key",
                "--SHOPPING_SERVICE_URL=" + url, "--baro.recipe.ingredient-alias.enabled=false");
        var operations = context.getBean(ElasticsearchOperations.class);
        var index = operations.indexOps(ProductDocument.class);
        if (!index.exists()) {
            index.createWithMapping();
        }
        operations.save(List.of(food(POTATO, "감자", "감자", "감자"), food(ONION, "양파", "양파", "양파"),
            food(UUID.randomUUID(), "국산 양파", "양파", "양파"), food(UUID.randomUUID(), "두부", "두부", "두부"),
            food(UUID.randomUUID(), "저염 새우젓", "젓갈", "새우젓")));
        index.refresh();
        var store = context.getBean(IngredientAliasRepository.class);
        if (!operations.indexOps(RecipeDocument.class).exists()) {
            store.request("PUT", "/recipe",
                Map.of("mappings", Map.of("properties", RecipeRepository.indexProperties())));
        }
        var keys = List.of("감자", "양파", "두부", "새우젓");
        var evidence = keys.stream().map(key -> new RecipeDocument.Evidence(key, key, "INGREDIENT")).toList();
        store.request("PUT", "/recipe/_doc/R?refresh=true", new RecipeDocument("R", "감자국", "감자, 양파, 두부, 새우젓",
            List.of("재료를 끓인다."), "local", "시험", "mfds", "abc", 1, null, null, "recipe-ko-v3",
            keys, List.of(), evidence, List.of()));
    }

    @AfterAll
    static void stop() {
        if (context != null) {
            context.close();
        }
        if (elastic != null) {
            elastic.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("장바구니 양파와 집 두부를 빼고 새우젓만 권하며 선호 유무와 관계없이 해석과 선택만 호출한다")
    void preservesRecipe(boolean preference) {
        var cart = mock(CartClient.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        var model = mock(LlmGateway.class);
        var user = UUID.randomUUID();
        when(cart.getCart(user)).thenReturn(ResponseDto.ok(new CartInfo(List.of(
            new CartItemInfo(UUID.randomUUID(), POTATO, "감자"), new CartItemInfo(UUID.randomUUID(), ONION, "양파")))));
        var intent = new RecipeInterpretation(Intent.RECOMMEND, List.of(), List.of(), List.of("두부"),
            List.of(), List.of(), List.of(), preference ? "감자국" : "");
        when(model.call(eq(LlmCallKind.INTERACTIVE), anyString(), eq(RecipeInterpretation.class)))
            .thenReturn(Optional.of(intent));
        var choice = new SourceSelection(Status.MATCH, "R", List.of(1), "감자국을 추천해요.");
        when(model.callInteractive(anyString(), eq(SourceSelection.class), eq("test")))
            .thenReturn(Optional.of(choice));
        var service = new RecipeRecommendService(cart, context.getBean(ProductSearchService.class),
            new RecipeAiService(model, "test"), context.getBean(RecipeRepository.class),
            new RecommendationMetrics(new SimpleMeterRegistry()));
        var query = preference ? "집에 두부가 있어. 감자국 부탁해." : "집에 두부가 있어.";

        var result = service.recommend(user, new RecipeRequest(query));

        assertThat(result.reason()).isEqualTo(RecipeRecommendReason.OK);
        assertThat(result.source().recipeId()).isEqualTo("R");
        assertThat(result.answer()).isEqualTo(choice.answer());
        assertThat(result.evidenceSteps()).singleElement().satisfies(step -> {
            assertThat(step.number()).isOne();
            assertThat(step.text()).isEqualTo("재료를 끓인다.");
        });
        assertThat(result.instructions()).contains("재료를 끓인다.");
        assertThat(result.cartUsed()).containsExactlyInAnyOrder("감자", "양파");
        assertThat(result.cartUnused()).isEmpty();
        assertThat(result.ingredientMatches()).extracting(match -> match.state())
            .containsExactly("IN_CART", "IN_CART", "AT_HOME", "NOT_FOUND_IN_CART");
        org.mockito.Mockito.verify(model).call(eq(LlmCallKind.INTERACTIVE), anyString(), eq(RecipeInterpretation.class));
        org.mockito.Mockito.verify(model).callInteractive(anyString(), eq(SourceSelection.class), eq("test"));
        org.mockito.Mockito.verifyNoMoreInteractions(model);
        assertThat(result.missingRecommendations()).singleElement().satisfies(card -> {
            assertThat(card.ingredientName()).isEqualTo("새우젓");
            assertThat(card.products()).extracting(product -> product.productName()).containsExactly("저염 새우젓");
        });
    }

    private static ProductDocument food(UUID id, String name, String category, String ingredient) {
        var product = new ProductDocument(id, name, UUID.randomUUID(), "SHOP_X", category, 1000L, "ON_SALE",
            Instant.EPOCH, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(product, "normalizedIngredientName", ingredient);
        return product;
    }

}
