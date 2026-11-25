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

/** 구매 후보 판정을 재현하는 로컬 측정기. 당시 Gemini 설정을 제공하는 JAR로 별도 컴파일하며 입력과 정답을 분리한다. */
public class PurchaseCardProbe {
    /** 과거 Gemini 평가 JAR의 관문을 감싸 서버 검증 전 모델 응답을 기록한다. */
    private static class RecordingGateway extends LlmGateway {
        /** 이번 실행에서 파싱된 원래 판정. 최종 구매 목록과 대조해 모델 거절과 서버 거절을 구분한다. */
        private RecipeGrounding.PurchaseSelection modelOutput;

        /** 평가 JAR의 클라이언트와 호출 지표를 그대로 사용한다. */
        RecordingGateway(ChatClient client, MeterRegistry registry, StandardEnvironment environment) {
            super(client, client, registry, environment);
        }

        /** 일반 호출 결과를 그대로 반환하면서 구매 판정 응답만 관측값으로 보관한다. */
        @Override
        public <T> Optional<T> call(LlmCallKind kind, String prompt, Class<T> type, Double temperature) {
            Optional<T> result = super.call(kind, prompt, type, temperature);
            result.filter(RecipeGrounding.PurchaseSelection.class::isInstance)
                .map(RecipeGrounding.PurchaseSelection.class::cast).ifPresent(value -> modelOutput = value);
            return result;
        }
    }

    /** queries는 구매 후보 검색 질의를 출력한다. series 또는 단일 입력은 모델과 서버의 구매 판정을 실행한다. */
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

    /** 한 번의 판정에 쓸 재료별 상품 후보, 사용자 구매 조건을 담은 발화, 조리 단계. */
    private record Scenario(List<PurchaseGroup> groups, List<String> messages, List<String> steps) {}

    /** 한 시나리오를 실행하고 모델 응답, 서버가 채택한 상품, 소요 시간을 측정용 JSON 한 줄로 출력한다. */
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
