package com.barofarm.ai.common.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

/** 모델 호출 실패를 빈 응답과 구분해 지표에 남기는지 확인한다. */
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
}
