package com.barofarm.ai.config;

import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding.PurchaseGroup;
import com.barofarm.ai.recommend.infrastructure.llm.RecipeGrounding;
import com.barofarm.ai.search.infrastructure.elasticsearch.ProductQueryFactory;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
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
    public static void main(String[] args) throws Exception {
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(LlmGateway.class))
            .setLevel(ch.qos.logback.classic.Level.DEBUG);
        var json = new ObjectMapper();
        var cases = json.readValue(Files.readString(Path.of(args[0])), new TypeReference<List<PurchaseGroup>>() { });
        if ("queries".equals(args[1])) {
            var queries = json.createObjectNode();
            var mapper = new JacksonJsonpMapper();
            for (var group : cases) {
                var q = ProductQueryFactory.purchaseCandidates(group.searchTerm(), PageRequest.of(0, 2));
                var request = SearchRequest.of(b -> b.query(q.getQuery()).sort(q.getSortOptions()).size(2)
                    .source(source -> source.filter(f -> f.includes(
                        "productId", "productName", "productCategoryName", "description"))));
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
            var gateway = new LlmGateway(chat, chat, meter) {
                @Override
                public <T> Optional<T> call(LlmCallKind kind, String prompt, Class<T> type, Double temperature) {
                    if ("no-examples".equals(args[1])) {
                        int first = prompt.indexOf("\n예시:");
                        int data = prompt.lastIndexOf("\n{\"ingredients\":");
                        if (first < 0 || data <= first) {
                            throw new IllegalStateException("Inspect the changed examples before comparing the prompts");
                        }
                        prompt = prompt.substring(0, first) + prompt.substring(data);
                    } else if (!"production".equals(args[1])) {
                        throw new IllegalArgumentException("Unknown comparison arm");
                    }
                    return super.call(kind, prompt, type, temperature);
                }
            };
            long start = System.nanoTime();
            var ids = new RecipeGrounding(gateway).confirmPurchases(cases);
            System.out.println("CARD_OBSERVATION " + json.writeValueAsString(Map.of(
                "arm", args[1], "elapsedMs", (System.nanoTime() - start) / 1_000_000,
                "model", environment.getRequiredProperty("spring.ai.google.genai.chat.options.model"),
                "allGroupsObserved", ids.size() == cases.size(), "selected", ids)));
        }
    }
}
