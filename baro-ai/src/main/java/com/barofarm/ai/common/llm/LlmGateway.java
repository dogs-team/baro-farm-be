package com.barofarm.ai.common.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.InterruptedIOException;
import java.net.http.HttpTimeoutException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/** 레시피 추천과 상품 재료 판정에 필요한 모델을 호출하고 응답을 자바 객체로 변환한다. */
@Slf4j
@Component
public class LlmGateway {

    /** 모델 응답이 늦어져도 다른 요청을 처리할 서버 스레드를 남겨 둔다. */
    private static final int INTERACTIVE_MAX_CONCURRENT = 5;

    /** LlmClientConfig가 응답 본문을 빼고 남긴 HTTP 상태 코드만 읽는다. */
    private static final Pattern PROVIDER_ERROR = Pattern.compile("OpenAI returned HTTP ([0-9]{3})");

    private static final String CALL_TIMER = "llm.call";

    /** 모델에 전달할 JSON 형식을 매번 생성하지 않도록 응답 타입별로 변환기를 재사용한다. */
    private final Map<Class<?>, BeanOutputConverter<?>> converters = new ConcurrentHashMap<>();

    /** 상품 색인과 재료 별칭 검토에 사용한다. 일시적인 실패는 설정에 따라 재시도한다. */
    private final ChatClient batchChatClient;

    /** 사용자가 응답을 기다리는 레시피 요청용 클라이언트. 호출 한 번의 읽기 제한이 짧다. */
    private final ChatClient interactiveChatClient;

    /** 호출 경로와 결과별로 횟수와 소요 시간을 집계한다. */
    private final MeterRegistry meterRegistry;

    /** 요청 해석과 레시피 선택이 서로 다른 모델을 사용해도 동시 호출 수는 합산한다. */
    private final Semaphore interactivePermits = new Semaphore(INTERACTIVE_MAX_CONCURRENT);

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
     * 호출 목적에 맞는 클라이언트로 요청하고 응답을 지정한 타입으로 변환한다.
     * 동시 요청 한도 초과, 호출 실패, 응답 변환 실패는 모두 빈 결과로 반환한다.
     */
    public <T> Optional<T> call(LlmCallKind kind, String prompt, Class<T> responseType) {
        if (kind == LlmCallKind.INTERACTIVE) {
            return callInteractive(prompt, responseType, null);
        }
        return invokeAndRecord(kind, batchChatClient, prompt, responseType, null);
    }

    /** 추천용 모델을 호출한다. 동시 호출 한도에 도달하면 기다리지 않고 빈 결과를 돌려준다. */
    public <T> Optional<T> callInteractive(String prompt, Class<T> responseType, String model) {
        if (!interactivePermits.tryAcquire()) {
            record(LlmCallKind.INTERACTIVE, "rejected", 0L);
            log.warn("LLM 요청 경로 격벽이 가득 차 이번 호출을 건너뜁니다. (동시 상한 {})", INTERACTIVE_MAX_CONCURRENT);
            return Optional.empty();
        }
        try {
            return invokeAndRecord(LlmCallKind.INTERACTIVE, interactiveChatClient, prompt, responseType, model);
        } finally {
            // 실패한 호출도 한도에서 빼야 다음 요청을 받을 수 있다.
            interactivePermits.release();
        }
    }

    /** 호출자는 빈 결과를 받더라도 지표에서는 응답이 비어 있던 경우와 예외를 구분한다. */
    private <T> Optional<T> invokeAndRecord(
        LlmCallKind kind, ChatClient client, String prompt, Class<T> responseType, String model
    ) {
        long startedAt = System.nanoTime();
        try {
            Optional<T> result = invoke(client, prompt, responseType, model);
            record(kind, result.isPresent() ? "success" : "empty", System.nanoTime() - startedAt);
            return result;
        } catch (RuntimeException e) {
            record(kind, "failed", System.nanoTime() - startedAt);
            log.warn("LLM 호출 실패 ({}) category={} elapsedMs={}", responseType.getSimpleName(),
                    failureCategory(e), (System.nanoTime() - startedAt) / 1_000_000);
            return Optional.empty();
        }
    }

    /** 모델 이름이 없거나 공백이면 클라이언트에 설정된 기본 모델을 사용한다. */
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
            logInteractiveUsage(response, responseType, started);
        }
        return convertResponse(response, converter);
    }

    /** 평가 도구가 이 로그에서 모델별 사용량을 읽는다. 제공되지 않은 사용량은 0과 구분한다. */
    private void logInteractiveUsage(ChatResponse response, Class<?> responseType, long started) {
        var metadata = response.getMetadata();
        var usage = metadata == null ? null : metadata.getUsage();
        boolean hasUsage = usage != null && !(usage instanceof EmptyUsage);
        log.debug("recipe.model type={} model={} promptTokens={} completionTokens={} totalTokens={} elapsedMs={}",
            responseType.getSimpleName(), metadata == null ? null : metadata.getModel(),
            hasUsage ? usage.getPromptTokens() : null, hasUsage ? usage.getCompletionTokens() : null,
            hasUsage ? usage.getTotalTokens() : null, (System.nanoTime() - started) / 1_000_000);
    }

    /** 변환 오류는 호출 실패로 기록해야 하므로 여기서 빈 결과로 바꾸지 않는다. */
    private <T> Optional<T> convertResponse(ChatResponse response, BeanOutputConverter<T> converter) {
        Optional<String> text = Optional.ofNullable(response)
            .map(ChatResponse::getResult)
            .map(Generation::getOutput)
            .map(AssistantMessage::getText);
        return text.map(converter::convert);
    }

    @SuppressWarnings("unchecked")
    private <T> BeanOutputConverter<T> converterFor(Class<T> responseType) {
        return (BeanOutputConverter<T>) converters.computeIfAbsent(responseType, BeanOutputConverter::new);
    }

    /** 평가 도구가 실패 원인을 구분할 수 있도록 바깥 예외부터 확인해 처음 알아낸 원인을 기록한다. */
    private static String failureCategory(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String statusCode = providerStatusCode(cause);
            if (statusCode != null) {
                return "provider_" + statusCode;
            }
            if (isTimeout(cause)) {
                return "timeout";
            }
            if (cause instanceof JsonProcessingException) {
                return "jsonprocessingexception";
            }
        }
        // 예외 메시지에는 사용자의 요청이 포함될 수 있어 예외 이름만 남긴다.
        return error.getClass().getSimpleName();
    }

    private static String providerStatusCode(Throwable cause) {
        if (!(cause instanceof TransientAiException || cause instanceof NonTransientAiException)) {
            return null;
        }
        String message = cause.getMessage();
        if (message == null) {
            return null;
        }
        var status = PROVIDER_ERROR.matcher(message);
        return status.matches() ? status.group(1) : null;
    }

    private static boolean isTimeout(Throwable cause) {
        return cause instanceof InterruptedIOException
            || cause instanceof HttpTimeoutException
            || cause instanceof TimeoutException;
    }

    /** 동시 호출 한도를 넘어 거절한 요청은 모델을 호출하지 않았으므로 소요 시간을 0으로 기록한다. */
    private void record(LlmCallKind kind, String outcome, long elapsedNanos) {
        Timer.builder(CALL_TIMER)
            .tag("kind", kind.name().toLowerCase(java.util.Locale.ROOT))
            .tag("outcome", outcome)
            .register(meterRegistry)
            .record(elapsedNanos, java.util.concurrent.TimeUnit.NANOSECONDS);
    }
}
