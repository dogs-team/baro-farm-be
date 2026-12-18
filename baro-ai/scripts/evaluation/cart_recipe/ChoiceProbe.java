package com.barofarm.ai.recipe.service;

import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.prompt.RecipePrompts;
import com.barofarm.ai.recipe.schema.QuotedSelection;
import com.barofarm.ai.recipe.schema.RecipeChoice;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.function.Predicate;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.service.ProductSearchService;
import java.util.Optional;
import org.springframework.ai.converter.BeanOutputConverter;

public class ChoiceProbe extends LlmGateway {
    private String prompt;

    private RecipeAiService.SourceSelection selected;
    private JsonNode purchaseReply;
    private JsonNode purchaseSchema;
    private final ObjectMapper mapper = new ObjectMapper();

    @Override
    public <T> Optional<T> call(com.barofarm.ai.common.llm.LlmCallKind kind, String text, Class<T> type) {
        if (type != RecipeAiService.PurchaseSelection.class) {
            throw new IllegalArgumentException(type.getName());
        }
        prompt = text;
        try {
            purchaseSchema = mapper.readTree(new BeanOutputConverter<>(type).getJsonSchema());
            return purchaseReply == null ? Optional.empty() : Optional.of(mapper.treeToValue(purchaseReply, type));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    ChoiceProbe() {
        super(null, null, null);
    }

    @Override
    public <T> Optional<T> callInteractive(String text, Class<T> type, String model) {
        prompt = text;
        return Optional.ofNullable(type.cast(selected));
    }

    // Use the locked product snapshot instead of querying a live index.
    static class Catalog extends ProductSearchService {
        final Map<String, List<ProductDocument>> index = new HashMap<>();
        Catalog() { super(null); }

        @Override
        public List<List<ProductDocument>> searchPurchaseCandidates(List<String> terms, int limit,
                                                                    IngredientAliases aliases) {
            return terms.stream().map(t -> searchSuitableCandidates(aliases.names(t), limit, p -> true)).toList();
        }

        @Override
        public List<ProductDocument> searchSuitableCandidates(List<String> names, int limit,
                                                              Predicate<ProductDocument> suitable) {
            return names.stream().flatMap(n -> index.getOrDefault(n, List.of()).stream())
                .filter(ProductDocument::isPurchasable).filter(suitable).limit(limit).toList();
        }
    }

    public static void main(String[] args) throws Exception {
        var json = new ObjectMapper();
        var input = new BufferedReader(new InputStreamReader(System.in));
        List<List<String>> groups = json.readValue(input.readLine(), new TypeReference<>() {});
        var aliases = new IngredientAliases(2, groups);
        var catalog = new Catalog();
        if (args.length == 1) {
            var products = json.readTree(new java.io.File(args[0])).get("product");
            for (var id : new java.util.TreeSet<>(products.properties().stream().map(Map.Entry::getKey).toList())) {
                var p = (com.fasterxml.jackson.databind.node.ObjectNode) products.get(id);
                p.retain("productId", "productName", "price", "status", "productCategoryName",
                    "ingredientNormalization", "normalizedIngredientName");
                var doc = json.treeToValue(p, ProductDocument.class);
                catalog.index.computeIfAbsent(doc.getNormalizedIngredientName(), k -> new ArrayList<>()).add(doc);
            }
        }
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RecipeAiService.class);
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        var gateway = new ChoiceProbe();
        var service = new RecipeAiService(gateway, "");
        var original = new RecipeAiService(gateway, "", true);
        var personalized = new RecipeAiService(gateway, "", true, true);
        var recommender = new RecipeRecommendService(null, catalog, service, null, null);
        var purchase = RecipeRecommendService.class.getDeclaredMethod("purchaseCards",
            List.class, List.class, RecipeDocument.class, IngredientAliases.class);
        purchase.setAccessible(true);
        var schema = new BeanOutputConverter<>(RecipeChoice.class);
        System.out.println("DATA " + json.writeValueAsString(json.readTree(schema.getJsonSchema())));
        String line;
        while ((line = input.readLine()) != null) {
            JsonNode row = json.readTree(line);
            var serverService = row.path("personalized").asBoolean() ? personalized : original;
            var cart = new ArrayList<CartProduct>();
            for (var p : row.get("products")) {
                var proof = json.treeToValue(p.get("proof"), IngredientAliases.ProductProof.class);
                cart.add(new CartProduct(p.get("productId").asText(), p.get("rawName").asText(),
                    p.get("category").asText(), p.get("term").asText(), proof));
            }
            var msgs = List.of(row.get("query").asText());
            var raw = json.treeToValue(row.get("intent"), RecipeInterpretation.class);
            var intent = new RecipeInterpretation(raw.intent(), cart.stream().map(CartProduct::indexedItem).toList(),
                raw.excludedIngredients(), raw.homeIngredients(), raw.requiredIngredients(), raw.excludedTools(),
                raw.conditionEvidence(), raw.semanticQuery());
            List<RecipeDocument> docs = json.convertValue(row.get("docs"), new TypeReference<>() {});
            var out = json.createObjectNode();
            if (!row.has("answers")) {
                gateway.prompt = null;
                if (row.path("server").asBoolean()) {
                    serverService.choose(cart, msgs, intent, docs, true, aliases);
                    var selectionSchema = new BeanOutputConverter<>(RecipeAiService.SourceSelection.class);
                    out.set("schema", json.readTree(selectionSchema.getJsonSchema()));
                } else {
                    service.choose(cart, msgs, intent, docs, true, aliases);
                }
                if (row.path("quoted").asBoolean()) {
                    if (!gateway.prompt.startsWith(RecipePrompts.RECOMMEND_REASON)) {
                        throw new IllegalStateException("unexpected recommendation prompt");
                    }
                    gateway.prompt = RecipePrompts.QUOTED_REASON
                        + gateway.prompt.substring(RecipePrompts.RECOMMEND_REASON.length());
                    out.set("schema", json.readTree(new BeanOutputConverter<>(QuotedSelection.class).getJsonSchema()));
                }
                if (row.path("brief").asBoolean()) {
                    if (!gateway.prompt.startsWith(RecipePrompts.SELECT_SOURCE)) {
                        throw new IllegalStateException("unexpected selection prompt");
                    }
                    gateway.prompt = RecipePrompts.BRIEF_REASON
                        + gateway.prompt.substring(RecipePrompts.SELECT_SOURCE.length());
                }
                out.put("prompt", gateway.prompt);
            } else {
                boolean eligible = docs.stream().allMatch(source ->
                    !RecipeChoiceValidator.conflictsWithConditions(source, intent, aliases)
                    && source.ingredientEvidence().stream().anyMatch(e -> source.hasIndexedQuote(e.quote())
                        && cart.stream().anyMatch(p -> aliases.matches(e.key(), p.normalizedIngredientName())
                            && p.confirmedFor(e.key(), aliases)
                            && source.usableCartProduct(e.quote(), p.rawName(), aliases))));
                out.put("eligible", eligible);
                for (var entry : row.get("answers").properties()) {

                    events.list.clear();
                    long start = System.nanoTime();
                    Optional<RecipeChoice> checked;
                    if (row.path("quoted").asBoolean()) {
                        var proposed = json.treeToValue(entry.getValue(), QuotedSelection.class);
                        checked = RecipeChoiceValidator.fromQuote(proposed, intent, docs, msgs, cart, true, aliases);
                    } else if (row.path("server").asBoolean()) {
                        gateway.selected = json.treeToValue(entry.getValue(), RecipeAiService.SourceSelection.class);
                        checked = serverService.choose(cart, msgs, intent, docs, true, aliases);
                        gateway.selected = null;
                    } else {
                        var proposed = json.treeToValue(entry.getValue(), RecipeChoice.class);
                        checked = RecipeChoiceValidator.validate(proposed, intent, docs, msgs, cart, true, aliases);
                    }
                    String key = entry.getKey();
                    out.put(key + "CheckMs", (System.nanoTime() - start) / 1e6);
                    out.set(key, json.valueToTree(checked.orElse(null)));
                    if (checked.isEmpty()) {
                        events.list.stream().map(e -> e.getFormattedMessage())
                            .filter(s -> s.startsWith("recipe.choice rejected=")).findFirst()
                            .ifPresent(s -> out.put(key + "Reason", s.substring(s.indexOf('=') + 1)));
                    }
                    if (checked.isPresent() && checked.get().status() == RecipeChoice.Status.MATCH) {
                        var result = checked.get();
                        var source = docs.stream().filter(d -> d.recipeId().equals(result.recipeId())).findFirst().orElseThrow();
                        gateway.prompt = null;
                        gateway.purchaseReply = row.path("purchaseReplies").get(key);
                        var cards = purchase.invoke(recommender, result.ingredients(), msgs, source, aliases);
                        if (gateway.prompt != null) {
                            out.put(key + "Prompt", gateway.prompt);
                            out.set("purchaseSchema", gateway.purchaseSchema);
                        }
                        out.set(key + "Cards", json.valueToTree(cards));
                    }
                }
            }
            System.out.println("DATA " + json.writeValueAsString(out));
        }
    }
}
