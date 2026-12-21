package evaluation;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.barofarm.ai.AiApplication;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.service.PublishedIngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.barofarm.ai.recipe.service.RecipeAiService;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.service.ProductSearchService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Compiled only against the extracted boot jar. Never packaged in the recommendation app. */
@Configuration(proxyBeanMethods = false)
public class EvaluationApp {
    static final ThreadLocal<Trace> active = new ThreadLocal<>();
    static final Path output = Path.of(System.getenv("EVALUATION_DIR"));
    static final ObjectMapper mapper = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        var app = new SpringApplication(AiApplication.class, EvaluationApp.class);
        app.addInitializers(ctx -> ctx.addBeanFactoryPostProcessor(factory -> {
            var registry = (BeanDefinitionRegistry) factory;
            registry.removeBeanDefinition("aliasChangeListener");
            String kafka = org.springframework.kafka.config.KafkaListenerConfigUtils.KAFKA_LISTENER_ANNOTATION_PROCESSOR_BEAN_NAME;
            if (registry.containsBeanDefinition(kafka)) registry.removeBeanDefinition(kafka);
        }));
        var context = app.run(args);
        var aliases = context.getBean(PublishedIngredientAliases.class);
        aliases.refresh();
        var capture = new AppenderBase<ILoggingEvent>() {
            protected void append(ILoggingEvent event) {
                Trace t = active.get();
                if (t == null) return;
                String msg = event.getFormattedMessage();
                if (msg.startsWith("recipe.model ") || msg.startsWith("LLM 호출 실패")
                    || msg.contains("격벽이 가득") || msg.startsWith("recipe.choice rejected=")) t.logs.add(msg);
            }
        };
        capture.start();
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("com.barofarm.ai")).addAppender(capture);
        publish("ready", String.valueOf(aliases.get().version()));
    }

    static void publish(String name, String text) throws java.io.IOException {
        Path pending = output.resolve(name + ".tmp");
        Files.writeString(pending, text, StandardOpenOption.CREATE_NEW);
        Files.move(pending, output.resolve(name), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    @Bean
    Filter traceFilter(PublishedIngredientAliases dictionary) {
        return (request, response, chain) -> {
            var req = (HttpServletRequest) request;
            String id = req.getHeader("X-Evaluation-Id");
            if (!req.getRequestURI().startsWith("/api/v1/recommendations/recipes/")
                    || id == null || !id.matches("[a-f0-9]{32}")) {
                ((HttpServletResponse) response).sendError(403);
                return;
            }
            var trace = new Trace();
            trace.values.put("version", dictionary.get().version());
            active.set(trace);
            try {
                chain.doFilter(request, response);
            } finally {
                active.remove();
                publish(id + ".json", mapper.writeValueAsString(trace.values));
            }
        };
    }

    @Bean
    static BeanPostProcessor observations() {
        return new BeanPostProcessor() {
            public Object postProcessAfterInitialization(Object bean, String name) {
                if ("off".equals(System.getenv("EVALUATION_TRACE")) ||
                    !(bean instanceof RecipeAiService || bean instanceof RecipeRepository
                      || bean instanceof LlmGateway || bean instanceof ProductSearchService)) return bean;
                var proxy = new ProxyFactory(bean);
                proxy.setProxyTargetClass(true);
                proxy.addAdvice((MethodInterceptor) call -> {
                    Trace t = active.get();
                    return t == null ? call.proceed() : t.observe(call);
                });
                return proxy.getProxy();
            }
        };
    }

    static class Trace {
        final Map<String,Object> values = new LinkedHashMap<>();
        final List<String> logs = new ArrayList<>();
        final List<String> failures = new ArrayList<>();
        final List<Object> models = new ArrayList<>();
        final List<Object> supplement = new ArrayList<>();
        final int[] calls = new int[3];

        Trace() {
            values.put("logs", logs);
            values.put("models", models);
            values.put("calls", calls);
            values.put("failures", failures);
            values.put("supplement", supplement);
            values.put("terms", List.of());
        }

        List<String> ids(Object docs) {
            return ((List<?>) docs).stream().map(d -> d instanceof RecipeDocument r ? r.recipeId()
                : ((ProductDocument) d).getProductId().toString()).toList();
        }

        Object observe(MethodInvocation call) throws Throwable {
            String method = call.getMethod().getName();
            Object[] a = call.getArguments();
            if (method.equals("choose")) values.put("offered", ids(a[3]));
            if (method.equals("searchPurchaseCandidates")) values.put("terms", a[0]);
            long start = System.nanoTime();
            int logIndex = logs.size();
            Object result;
            try {
                if (method.equals("searchPurchaseCandidates") && "products".equals(System.getenv("EVALUATION_FAULT"))) {
                    throw new IllegalStateException("simulated product search failure");
                }
                result = call.proceed();
            } catch (Throwable e) {
                String stage = method.equals("searchPurchaseCandidates") ? "products" : method;
                failures.add(stage + ":" + e.getClass().getSimpleName());
                throw e;
            }
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (List.of("searchPublic", "choose", "interpretSingle", "searchPurchaseCandidates",
                    "findByIds").contains(method)) values.put(method + "Ms", ms);
            Object value = result instanceof Optional<?> o ? o.orElse(null) : result;
            switch (method) {
                case "call", "callInteractive" -> {
                    String type = ((Class<?>) a[method.equals("call") ? 2 : 1]).getSimpleName();
                    int i = switch (type) {
                        case "RecipeInterpretation" -> 0;
                        case "SourceSelection" -> 1;
                        default -> throw new IllegalStateException(type);
                    };
                    String stage = List.of("interpret", "choose").get(i);
                    var recent = logs.subList(logIndex, logs.size());
                    boolean rejected = recent.stream().anyMatch(line -> line.contains("격벽이 가득"));
                    if (!rejected) calls[i]++;
                    var model = new LinkedHashMap<String,Object>();
                    model.put("stage", stage);
                    model.put("ms", ms);
                    model.put("output", value);
                    model.put("attempted", !rejected);
                    models.add(model);
                    if (i == 0) values.put("raw", value);
                    if (value == null) {
                        String reason = recent.stream().filter(l -> l.contains("category="))
                            .map(l -> l.split("category=")[1].split(" ")[0]).findFirst().orElse(rejected ? "blocked" : "empty");
                        failures.add(stage + ":" + reason);
                    }
                }
                case "interpretSingle", "choose" -> {
                    values.put(method.equals("interpretSingle") ? "accepted" : "choice", value);
                    if (value == null && failures.isEmpty()) failures.add(method + ":rejected");
                }
                case "searchPublic" -> {
                    if (call.getThis() instanceof RecipeRepository) values.put("candidates", ids(value));
                }
                case "searchPurchaseCandidates" -> values.put("initial", ((List<?>) value).stream().map(this::ids).toList());
                case "searchSuitableCandidates" -> supplement.add(Map.of("names", a[0], "ids", ids(value)));
                default -> { }
            }
            return result;
        }
    }
}
