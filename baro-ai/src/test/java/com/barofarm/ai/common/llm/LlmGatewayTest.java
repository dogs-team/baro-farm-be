package com.barofarm.ai.common.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;

/** 추천과 배치 요청의 클라이언트 선택, 동시 호출 제한과 결과 지표를 확인한다. */
class LlmGatewayTest {

    private record Answer(String text) { }

    @Test
    @DisplayName("호출이 예외로 끝나면 outcome=failed로 기록하고 호출자에게는 빈 결과를 돌려준다")
    void call_recordsFailedAndReturnsEmpty_whenClientThrows() {
        ChatClient batch = mock(ChatClient.class);
        ChatClient interactive = mock(ChatClient.class);
        when(interactive.prompt()).thenThrow(new RuntimeException("timeout"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LlmGateway gateway = new LlmGateway(batch, interactive, registry);

        Optional<Answer> result = gateway.call(LlmCallKind.INTERACTIVE, "안녕", Answer.class);

        assertThat(result).isEmpty();
        assertThat(registry.get("llm.call").tag("kind", "interactive").tag("outcome", "failed").timer().count())
            .isEqualTo(1);
        assertThat(registry.find("llm.call").tag("outcome", "empty").timer()).isNull();
    }

    @Test
    @DisplayName("추천 다섯 건이 진행 중이면 추가 추천만 거절하고 배치 호출과 실패 후 새 추천을 받는다")
    void rejectsOnlyWhileAllInteractiveCallsAreBusy() throws Exception {
        int limit = 5;
        CountDownLatch started = new CountDownLatch(limit);
        CountDownLatch release = new CountDownLatch(1);
        ChatClient interactive = mock(ChatClient.class);
        when(interactive.prompt()).thenAnswer(invocation -> {
            started.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("진행 중인 요청을 해제하지 못했습니다.");
            }
            throw new RuntimeException("timeout");
        });
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ChatClient batch = ChatClient.create(prompt -> new ChatResponse(
            List.of(new Generation(new AssistantMessage("{\"text\":\"감자\"}")))));
        LlmGateway gateway = new LlmGateway(batch, interactive, registry);

        try (var executor = Executors.newFixedThreadPool(limit)) {
            try {
                for (int i = 0; i < limit; i++) {
                    executor.submit(() -> gateway.call(LlmCallKind.INTERACTIVE, "진행 중", Answer.class));
                }
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

                assertThat(gateway.callInteractive("초과 요청", Answer.class, "choice-model")).isEmpty();
                assertThat(gateway.call(LlmCallKind.BATCH, "상품 재료 찾기", Answer.class))
                    .contains(new Answer("감자"));
                assertThat(registry.get("llm.call").tag("kind", "interactive").tag("outcome", "rejected")
                    .timer().count()).isEqualTo(1);
            } finally {
                release.countDown();
            }
        }

        gateway.call(LlmCallKind.INTERACTIVE, "다음 요청", Answer.class);
        assertThat(registry.get("llm.call").tag("kind", "interactive").tag("outcome", "failed").timer().count())
            .isEqualTo(limit + 1);
    }

    @Test
    @DisplayName("배치 요청은 추천용 클라이언트가 실패해도 배치 모델의 응답을 반환한다")
    void batchUsesItsOwnClient() {
        ChatClient interactive = mock(ChatClient.class);
        when(interactive.prompt()).thenThrow(new RuntimeException("timeout"));
        ChatClient batch = ChatClient.create(prompt -> new ChatResponse(
            List.of(new Generation(new AssistantMessage("{\"text\":\"감자\"}")))));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LlmGateway gateway = new LlmGateway(batch, interactive, registry);

        Optional<Answer> result = gateway.call(LlmCallKind.BATCH, "상품명에서 재료 찾기", Answer.class);

        assertThat(result).contains(new Answer("감자"));
        assertThat(registry.get("llm.call").tag("kind", "batch").tag("outcome", "success").timer().count())
            .isEqualTo(1);
    }

    @Test
    @DisplayName("모델이 답을 보내지 않으면 빈 결과로 기록한다")
    void noAnswerIsRecordedAsEmpty() {
        ChatClient client = ChatClient.create(prompt -> new ChatResponse(List.of()));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LlmGateway gateway = new LlmGateway(mock(ChatClient.class), client, registry);

        assertThat(gateway.call(LlmCallKind.INTERACTIVE, "재료 찾기", Answer.class)).isEmpty();

        assertThat(registry.get("llm.call").tag("outcome", "empty").timer().count()).isEqualTo(1);
        assertThat(registry.find("llm.call").tag("outcome", "failed").timer()).isNull();
    }

    @Test
    @DisplayName("모델이 잘못된 JSON을 보내면 호출자에게 빈 결과를 반환하고 실패로 기록한다")
    void invalidAnswerIsRecordedAsFailure() {
        ChatClient client = ChatClient.create(prompt -> new ChatResponse(
            List.of(new Generation(new AssistantMessage("{")))));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LlmGateway gateway = new LlmGateway(mock(ChatClient.class), client, registry);

        assertThat(gateway.call(LlmCallKind.INTERACTIVE, "재료 찾기", Answer.class)).isEmpty();

        assertThat(registry.get("llm.call").tag("outcome", "failed").timer().count()).isEqualTo(1);
        assertThat(registry.find("llm.call").tag("outcome", "empty").timer()).isNull();
    }

    @Test
    @DisplayName("모델 호출 실패 로그에는 요청 원문을 빼고 HTTP 상태 코드와 시간 초과를 구분한다")
    void reportsSafeFailureCategories() {
        ChatClient client = mock(ChatClient.class);
        when(client.prompt())
            .thenThrow(new RuntimeException("요청 원문", new TransientAiException("OpenAI returned HTTP 429")))
            .thenThrow(new RuntimeException("요청 원문", new HttpTimeoutException("응답 지연")))
            .thenThrow(new NonTransientAiException("OpenAI returned HTTP 400 요청 원문"));
        LlmGateway gateway = new LlmGateway(mock(ChatClient.class), client, new SimpleMeterRegistry());

        Logger logger = (Logger) LoggerFactory.getLogger(LlmGateway.class);
        var warnings = new ListAppender<ILoggingEvent>();
        warnings.start();
        logger.addAppender(warnings);
        try {
            for (int request = 0; request < 3; request++) {
                assertThat(gateway.call(LlmCallKind.INTERACTIVE, "요청 원문", Answer.class)).isEmpty();
            }
        } finally {
            logger.detachAppender(warnings);
            warnings.stop();
        }

        var messages = warnings.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(messages).allSatisfy(message -> assertThat(message).doesNotContain("요청 원문"));
        assertThat(messages).satisfiesExactly(
            message -> assertThat(message).contains("category=provider_429 "),
            message -> assertThat(message).contains("category=timeout "),
            message -> assertThat(message).contains("category=NonTransientAiException "));
    }
}
