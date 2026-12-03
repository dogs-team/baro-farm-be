package com.barofarm.ai.config;

import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.PurchaseGroup;
import com.barofarm.ai.search.infrastructure.elasticsearch.ProductQueryFactory;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.PageRequest;

/** Opt-in local probe. The input contains only product facts, never expected matches. */
public class PurchaseCardProbe {
    private static class RecordingGateway extends LlmGateway {
        private RecipeGrounding.PurchaseSelection modelOutput;

        RecordingGateway(ChatClient client, MeterRegistry registry, StandardEnvironment environment) {
            super(client, client, registry, environment);
        }

        @Override
        public <T> Optional<T> call(LlmCallKind kind, String prompt, Class<T> type, Double temperature) {
            Optional<T> result = super.call(kind, prompt, type, temperature);
            result.filter(RecipeGrounding.PurchaseSelection.class::isInstance)
                .map(RecipeGrounding.PurchaseSelection.class::cast).ifPresent(value -> modelOutput = value);
            return result;
        }
    }

    public static void main(String[] args) throws Exception {
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(LlmGateway.class))
            .setLevel(ch.qos.logback.classic.Level.DEBUG);
        var json = new ObjectMapper();
        var input = Files.readString(Path.of(args[0]));
        if ("queries".equals(args[1])) {
            var queries = json.createObjectNode();
            var mapper = new JacksonJsonpMapper();
            for (var group : json.readValue(input, new TypeReference<List<PurchaseGroup>>() { })) {
                var q = ProductQueryFactory.purchaseCandidates(group.searchTerm(), PageRequest.of(0, 2));
                var request = SearchRequest.of(b -> b.query(q.getQuery()).sort(q.getSortOptions()).size(2)
                    .source(source -> source.filter(f -> f.includes(
                        "productId", "productName", "productCategoryName"))));
                try (var buffer = new StringWriter(); var generator = mapper.jsonProvider().createGenerator(buffer)) {
                    request.serialize(generator, mapper);
                    generator.flush();
                    queries.set(group.ingredientId(), json.readTree(buffer.toString()));
                }
            }
            System.out.println(json.writeValueAsString(queries));
            return;
        }
        var environment = new StandardEnvironment();
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
            .forEach(environment.getPropertySources()::addLast);
        var config = new LlmClientConfig();
        try (var client = config.interactiveGenAiClient(environment)) {
            var chat = config.interactiveChatClient(client, ToolCallingManager.builder().build(),
                new DefaultListableBeanFactory().getBeanProvider(ObservationRegistry.class), environment);
            var meter = new SimpleMeterRegistry();
            var gateway = new RecordingGateway(chat, meter, environment);
            if ("series".equals(args[1])) {
                for (var request : json.readValue(input, new TypeReference<List<Scenario>>() { })) {
                    observe(json, gateway, environment, request);
                }
            } else {
                observe(json, gateway, environment, new Scenario(
                    json.readValue(input, new TypeReference<List<PurchaseGroup>>() { }),
                    json.readValue(args[1], new TypeReference<List<String>>() { }),
                    json.readValue(args[2], new TypeReference<List<String>>() { })));
            }
        }
    }

    private record Scenario(List<PurchaseGroup> groups, List<String> messages, List<String> steps) {}

    private static void observe(ObjectMapper json, RecordingGateway gateway, StandardEnvironment environment,
                                Scenario request) throws Exception {
        gateway.modelOutput = null;
        long start = System.nanoTime();
        var selected = new RecipeGrounding(gateway).confirmPurchases(request.groups(), request.messages(), request.steps());
        System.out.println("CARD_OBSERVATION " + json.writeValueAsString(Map.of(
            "messages", request.messages(), "elapsedMs", (System.nanoTime() - start) / 1_000_000,
            "model", environment.getRequiredProperty("spring.ai.google.genai.chat.options.model"),
            "allGroupsObserved", selected.size() == request.groups().size(), "selected", selected,
            "modelOutput", json.valueToTree(gateway.modelOutput))));
    }
}
