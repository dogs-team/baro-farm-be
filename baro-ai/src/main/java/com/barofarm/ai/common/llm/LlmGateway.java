package com.barofarm.ai.common.llm;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 레시피와 재료 해석이 모델을 호출하는 관문.
 *
 * 이 클래스를 만든 이유는 호출 지점마다 정책이 달랐기 때문이다. 색인 경로와 추천 경로가 같은
 * 30초 × 3회를 쓰고 있었고, 응답 형식을 스키마로 못 박는 곳과 프롬프트 문장으로만 부탁하는 곳이
 * 섞여 있었으며, 실패했을 때 남는 흔적은 로그 한 줄뿐이라 "LLM이 요즘 얼마나 실패하는지"를
 * 아무도 알 수 없었다. 관문을 하나 두면 이 셋을 한 곳에서 정한다.
 *
 * <p><b>여기서 정하는 것</b>
 * <ol>
 *   <li><b>예산</b> — {@link LlmCallKind}에 따라 3초짜리 클라이언트와 30초짜리 클라이언트 중 하나를 고른다</li>
 *   <li><b>격벽</b> — 요청 경로의 동시 호출을 {@value #INTERACTIVE_MAX_CONCURRENT}개로 묶는다.
 *       모델 제공자가 느려져도 Tomcat 요청 스레드가 그 수만큼만 잡히므로, 검색·자동완성 같은
 *       LLM과 무관한 API가 함께 죽지 않는다. 자리가 없으면 기다리지 않고 즉시 빈 결과다 —
 *       기다리게 하면 격벽을 둔 의미가 없다</li>
 *   <li><b>구조화 출력</b> — 응답 타입의 JSON 스키마를 모델에 넘긴다. 프롬프트로 형식을
 *       부탁하는 것보다 훨씬 안정적이다(그래도 파싱 실패가 0이 되지는 않아 아래에서 예외를 잡는다)</li>
 *   <li><b>관측</b> — 호출 수·지연·결과를 {@code llm.call} 타이머에 남긴다. 태그는 종류와 결과이고,
 *       결과는 {@code success}·{@code empty}·{@code failed}(타임아웃·429·파싱 실패)·{@code rejected}(격벽) 넷이다</li>
 *   <li><b>실패의 표현</b> — 예외를 올리지 않고 {@link Optional#empty()}로 돌려준다. LLM 실패는
 *       이 서비스에서 오류가 아니라 "이번엔 못 만들었다"는 상태이고, 호출자들이 전부 그렇게 다룬다</li>
 * </ol>
 *
 * <p><b>여기서 정하지 않는 것</b>: 프롬프트 문구. 문구는 호출자가 소유한다 — 레시피 프롬프트는
 * 골든셋 15종 × 3회로 검증된 문장이라(69.0% → 90.5%) 이 관문이 임의로 손대면 그 측정이 무효가 된다.
 * 현재 레시피 추천은 입력을 JSON으로 직렬화하고, 과거 평가 프롬프트는 {@link #asData(String)}를 쓴다.
 */
@Slf4j
@Component
public class LlmGateway {

    /**
     * 요청 경로에서 동시에 나갈 수 있는 LLM 호출 수.
     *
     * 5로 정한 근거: 이 값이 곧 "모델 제공자가 완전히 멈췄을 때 묶이는 Tomcat 요청 스레드 수"의 상한이다.
     * 요청 경로 상한이 3초이므로 최악에도 5개 스레드가 3초씩 잡히고, 기본 스레드 수(200)의 2.5%다.
     * 나머지 195개는 검색·추천처럼 LLM을 거치지 않는 요청을 계속 받는다.
     */
    private static final int INTERACTIVE_MAX_CONCURRENT = 5;

    /** 호출 수·지연·결과를 남기는 타이머 이름 */
    private static final String CALL_TIMER = "llm.call";

    /** 응답 타입마다 한 번만 만들어 두는 변환기 — 스키마 생성이 매 호출 반복될 이유가 없다 */
    private final Map<Class<?>, BeanOutputConverter<?>> converters = new ConcurrentHashMap<>();

    /** 상품 색인과 배치 평가에 사용하는 채팅 클라이언트. 일시적인 실패는 설정에 따라 재시도한다. */
    private final ChatClient batchChatClient;

    /** 사용자가 응답을 기다리는 레시피 요청용 클라이언트. 호출 한 번의 읽기 제한이 짧다. */
    private final ChatClient interactiveChatClient;

    /** 호출 경로와 결과별로 횟수와 소요 시간을 집계한다. */
    private final MeterRegistry meterRegistry;

    /** 요청 경로 격벽 — 자리가 없으면 기다리지 않고 거절한다 */
    private final Semaphore interactivePermits = new Semaphore(INTERACTIVE_MAX_CONCURRENT);

    /** 호출 성격에 맞게 서로 다른 정책의 클라이언트를 주입받는다. */
    public LlmGateway(
        @Qualifier("recommendationBatchChatClient") ChatClient batchChatClient,
        @Qualifier("interactiveChatClient") ChatClient interactiveChatClient,
        MeterRegistry meterRegistry
    ) {
        this.batchChatClient = batchChatClient;
        this.interactiveChatClient = interactiveChatClient;
        this.meterRegistry = meterRegistry;
    }

    /**
     * 자유 생성·재료명 추출 평가에서는 과거 프롬프트와 같은 입력을 만들기 위해 치환값에서 중괄호를 지운다.
     * null은 빈 문자열로 바꾼다. 현재 원문 기반 레시피는 상품명과 발화를 JSON으로 직렬화한다.
     */
    public static String asData(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("{", "").replace("}", "");
    }

    /**
     * 프롬프트를 보내고 응답을 {@code responseType}으로 받는다.
     *
     * @param kind         호출 경로 — 예산과 격벽이 여기서 갈린다
     * @param prompt       호출자가 입력 데이터를 포함해 완성한 사용자 메시지
     * @param responseType 받을 타입. 이 타입의 JSON 스키마가 모델에 전달된다
     * @param temperature  이전 호출자와 호환하기 위한 값. OpenAI 요청은 모델 기본 온도를 사용한다
     * @return 파싱된 응답. 격벽 거절·호출 실패·파싱 실패는 전부 {@link Optional#empty()}
     */
    public <T> Optional<T> call(LlmCallKind kind, String prompt, Class<T> responseType, Double temperature) {
        if (kind != LlmCallKind.INTERACTIVE) {
            return timed(kind, responseType, () -> invoke(batchChatClient, prompt, responseType, null));
        }
        return callInteractive(prompt, responseType, null);
    }

    /** 요청 클라이언트의 예산과 격벽을 공유한다. 모델을 지정하지 않으면 클라이언트 기본값을 사용한다. */
    public <T> Optional<T> callInteractive(String prompt, Class<T> responseType, String model) {
        LlmCallKind kind = LlmCallKind.INTERACTIVE;
        // 격벽: 자리가 없으면 호출하지 않고 즉시 돌아간다. 기다리면 요청 스레드가 쌓여 격벽이 무의미해진다.
        if (!interactivePermits.tryAcquire()) {
            record(kind, "rejected", 0L);
            log.warn("LLM 요청 경로 격벽이 가득 차 이번 호출을 건너뜁니다. (동시 상한 {})", INTERACTIVE_MAX_CONCURRENT);
            return Optional.empty();
        }
        try {
            return timed(kind, responseType, () -> invoke(interactiveChatClient, prompt, responseType, model));
        } finally {
            interactivePermits.release();
        }
    }

    /**
     * 실제 호출·파싱. 예외는 여기서 삼키지 않고 {@link #timed}로 올린다 — 거기서 {@code failed}로 기록한 뒤
     * 빈 결과로 바꾼다. 2026-09-09까지는 여기서 잡아 버려 타임아웃·429·파싱 실패가 전부 {@code empty}로만 남았다.
     */
    private <T> Optional<T> invoke(ChatClient client, String prompt, Class<T> responseType, String model) {
        BeanOutputConverter<T> converter = converterFor(responseType);
        var options = OpenAiChatOptions.builder().outputSchema(converter.getJsonSchema());
        if (model != null && !model.isBlank()) {
            options.model(model);
        }

        long started = System.nanoTime();
        ChatResponse response = client.prompt()
            .options(options.build())
            // 이미 완성된 메시지를 전달해 JSON 예시와 판매명이 템플릿 치환을 거치지 않게 한다.
            .messages(new UserMessage(prompt))
            .call()
            .chatResponse();

        if (log.isDebugEnabled() && client == interactiveChatClient && response != null) {
            var metadata = response.getMetadata();
            var usage = metadata == null ? null : metadata.getUsage();
            boolean provided = usage != null && !(usage instanceof EmptyUsage);
            log.debug("recipe.model type={} model={} promptTokens={} completionTokens={} totalTokens={} elapsedMs={}",
                responseType.getSimpleName(), metadata == null ? null : metadata.getModel(),
                provided ? usage.getPromptTokens() : null, provided ? usage.getCompletionTokens() : null,
                provided ? usage.getTotalTokens() : null, (System.nanoTime() - started) / 1_000_000);
        }
        return Optional.ofNullable(response).map(ChatResponse::getResult).map(Generation::getOutput)
            .map(AssistantMessage::getText).map(converter::convert);
    }

    /** 응답 타입으로 JSON 스키마와 변환기를 찾아 재사용한다. 캐시의 키와 변환 대상 타입은 같다. */
    @SuppressWarnings("unchecked")
    private <T> BeanOutputConverter<T> converterFor(Class<T> responseType) {
        return (BeanOutputConverter<T>) converters.computeIfAbsent(responseType, BeanOutputConverter::new);
    }

    /**
     * 호출을 재고 결과 태그와 함께 남긴다. 실패는 {@code failed}로 기록한 뒤 빈 결과로 바꾼다 —
     * 호출자들이 전부 "못 만들었다"로 다루므로 예외를 올리지 않는다.
     */
    private <T> Optional<T> timed(
        LlmCallKind kind, Class<T> responseType, java.util.function.Supplier<Optional<T>> call
    ) {
        long startedAt = System.nanoTime();
        try {
            Optional<T> result = call.get();
            record(kind, result.isPresent() ? "success" : "empty", System.nanoTime() - startedAt);
            return result;
        } catch (RuntimeException e) {
            record(kind, "failed", System.nanoTime() - startedAt);
            log.warn("LLM 호출 실패 ({}) category={} elapsedMs={}", responseType.getSimpleName(),
                    failureCategory(e), (System.nanoTime() - startedAt) / 1_000_000);
            return Optional.empty();
        }
    }

    /** 공급자의 원문 오류에는 요청 내용이 포함될 수 있어 측정용 분류만 기록한다. */
    private static String failureCategory(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if ((cause instanceof org.springframework.ai.retry.TransientAiException
                || cause instanceof org.springframework.ai.retry.NonTransientAiException)
                && cause.getMessage() != null && cause.getMessage().matches("OpenAI returned HTTP [0-9]{3}")) {
                return "provider_" + cause.getMessage().substring("OpenAI returned HTTP ".length());
            }
            if (cause instanceof java.io.InterruptedIOException
                || cause instanceof java.net.http.HttpTimeoutException
                || cause instanceof java.util.concurrent.TimeoutException) {
                return "timeout";
            }
            if (cause instanceof com.fasterxml.jackson.core.JsonProcessingException) {
                return "jsonprocessingexception";
            }
        }
        return error.getClass().getSimpleName();
    }

    /** 호출 경로·결과별 타이머에 경과 시간을 기록한다. 동시 호출 제한으로 즉시 거절한 경우에는 0ns를 기록한다. */
    private void record(LlmCallKind kind, String outcome, long elapsedNanos) {
        Timer.builder(CALL_TIMER)
            .tag("kind", kind.name().toLowerCase(java.util.Locale.ROOT))
            .tag("outcome", outcome)
            .register(meterRegistry)
            .record(elapsedNanos, java.util.concurrent.TimeUnit.NANOSECONDS);
    }
}
