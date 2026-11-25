package com.barofarm.ai.config;

import com.google.genai.Client;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/**
 * 상품 임베딩과 레시피 호출에는 OpenAI를, 리뷰 요약에는 Gemini를 사용한다.
 * 사용자가 기다리는 레시피 요청에는 읽기 제한 3초와 단일 시도를 적용한다.
 * 배치 클라이언트는 읽기 제한 30초를 사용하며 일시적 실패 시 최대 세 번 시도한다.
 */
@Configuration
public class LlmClientConfig {

    /** 배치 경로의 타임아웃 */
    private static final Duration BATCH_CALL_TIMEOUT = Duration.ofSeconds(30);

    /** 배치 경로에서 일시적 오류(429·5xx)에 대응하는 총 시도 횟수 */
    private static final int BATCH_RETRY_ATTEMPTS = 3;

    /** 첫 번째 재시도 전 초기 대기 시간 (1.0초) */
    private static final double RETRY_INITIAL_DELAY_SECONDS = 1.0;

    /** 지수 백오프로 증가하는 재시도 대기 시간의 상한 (10.0초) */
    private static final double RETRY_MAX_DELAY_SECONDS = 10.0;

    /**
     * 요청 경로(레시피 추천) 호출 1회의 상한.
     *
     * 게이트웨이 응답 상한(5초)보다 짧게 둔다 — 그보다 오래 붙잡아 봐야 사용자는 이미 끊긴 뒤다.
     * 장바구니 조회(최대 3초)와 부족 재료 검색이 같은 요청 안에서 앞뒤로 붙으므로 3초로 맞췄다.
     */
    private static final Duration INTERACTIVE_CALL_TIMEOUT = Duration.ofSeconds(3);

    /**
     * 리뷰 요약에 사용할 저수준 통신 클라이언트({@link Client})를 만든다.
     *
     * @param timeout  호출 1회의 상한
     * @param attempts 총 시도 횟수 (1이면 재시도 없음)
     */
    private static Client buildClient(String apiKey, Duration timeout, int attempts) {
        return Client.builder()
            .apiKey(apiKey)
            .httpOptions(httpOptions(timeout, attempts).build())
            .build();
    }

    /**
     * 통신 옵션만 따로 조립한다 — 테스트가 {@code baseUrl}을 로컬 스텁으로 바꿔 끼워 실제 요청 수를 셀 수 있게.
     *
     * <p>{@code attempts}가 1이어도 재시도 옵션을 비워 두지 않는다. 비우면 SDK가 기본 5회 재시도를 설치한다.
     * 1회일 때는 대기까지 0으로 둔다 — {@code attempts(1)}만으로는 429 응답 뒤 한 번 잠드는 경로가 남는다.
     */
    static HttpOptions.Builder httpOptions(Duration timeout, int attempts) {
        HttpRetryOptions.Builder retry = HttpRetryOptions.builder().attempts(attempts);
        if (attempts > 1) {
            retry.initialDelay(RETRY_INITIAL_DELAY_SECONDS).maxDelay(RETRY_MAX_DELAY_SECONDS);
        } else {
            retry.initialDelay(0.0).maxDelay(0.0);
        }
        return HttpOptions.builder()
            .timeout((int) timeout.toMillis())
            .retryOptions(retry.build());
    }

    /** 리뷰 요약용 Google GenAI 클라이언트에 필요한 설정값을 읽는다. */
    private static String apiKey(Environment environment) {
        return environment.getRequiredProperty("spring.ai.google.genai.api-key");
    }

    /**
     * 리뷰 요약용 Google GenAI 채팅 모델이 사용할 배치 클라이언트.
     */
    @Bean
    @Primary
    Client googleGenAiClient(Environment environment) {
        return buildClient(apiKey(environment), BATCH_CALL_TIMEOUT, BATCH_RETRY_ATTEMPTS);
    }

    /**
     * 배치 경로 {@link ChatClient}. 자동설정이 만든 채팅 모델을 그대로 감싼다.
     *
     * {@code @Primary}인 이유: 이 저장소에서 {@code ChatClient}를 한정자 없이 주입받는 곳
     * (리뷰 요약)이 배치 성격이기 때문이다.
     */
    @Bean
    @Primary
    public ChatClient chatClient(@Qualifier("googleGenAiChatModel") ChatModel chatModel) {
        return ChatClient.builder(chatModel).build();
    }

    /** 사용자가 기다리는 레시피 호출용 빈. 짧은 읽기 제한을 적용하고 한 번만 시도한다. */
    @Bean("interactiveChatClient")
    ChatClient openAiInteractiveChatClient(
        Environment environment, ObservationRegistry observationRegistry
    ) {
        return openAiChatClient(environment, observationRegistry,
            INTERACTIVE_CALL_TIMEOUT, RetryTemplate.builder().maxAttempts(1).build());
    }

    /** 추천의 배치 호출용 OpenAI 빈. 요청 경로와 별도로 긴 읽기 제한과 재시도 정책을 사용한다. */
    @Bean("recommendationBatchChatClient")
    ChatClient openAiBatchChatClient(
        Environment environment, ObservationRegistry observationRegistry
    ) {
        return openAiChatClient(environment, observationRegistry, BATCH_CALL_TIMEOUT, openAiBatchRetry());
    }

    /** 상품명으로 product 인덱스의 벡터를 만드는 모델. 문서 매핑과 같은 768차원을 요청한다. */
    @Bean
    @Primary
    OpenAiEmbeddingModel openAiEmbeddingModel(
        Environment environment, ObservationRegistry observationRegistry
    ) {
        var options = OpenAiEmbeddingOptions.builder()
            .model("text-embedding-3-small")
            .dimensions(768)
            .build();
        return new OpenAiEmbeddingModel(openAiApi(environment, BATCH_CALL_TIMEOUT),
            MetadataMode.EMBED, options, openAiBatchRetry(), observationRegistry);
    }

    /** 배치 호출에서 일시적 HTTP 오류나 연결 실패를 재시도한다. 대기 시간을 늘려 가며 총 시도 횟수를 제한한다. */
    private static RetryTemplate openAiBatchRetry() {
        return RetryTemplate.builder()
            .maxAttempts(BATCH_RETRY_ATTEMPTS)
            .exponentialBackoff(Math.round(RETRY_INITIAL_DELAY_SECONDS * 1000), 2.0,
                Math.round(RETRY_MAX_DELAY_SECONDS * 1000))
            .retryOn(TransientAiException.class)
            .retryOn(ResourceAccessException.class)
            .build();
    }

    /** 408·429·5xx를 재시도 가능한 오류로 분류한다. 예외 메시지에는 HTTP 상태 코드만 남긴다. */
    private static DefaultResponseErrorHandler openAiResponseErrorHandler() {
        return new DefaultResponseErrorHandler() {
            @Override
            public void handleError(URI url, HttpMethod method, ClientHttpResponse response) throws IOException {
                HttpStatusCode status = response.getStatusCode();
                // 제공자 응답 본문에는 인증 정보나 요청 내용이 담길 수 있다.
                String message = "OpenAI returned HTTP " + status.value();
                if (status.is5xxServerError() || status.value() == 429 || status.value() == 408) {
                    throw new TransientAiException(message);
                }
                throw new NonTransientAiException(message);
            }
        };
    }

    /** 동일한 추천 모델에 호출 경로별 읽기 제한과 재시도 정책을 적용한 클라이언트를 만든다. */
    private static ChatClient openAiChatClient(
        Environment environment, ObservationRegistry observationRegistry, Duration timeout, RetryTemplate retryTemplate
    ) {
        OpenAiChatOptions options = OpenAiChatOptions.builder()
            .model("gpt-6-luna")
            .reasoningEffort("none")
            .store(false)
            .build();
        OpenAiChatModel model = OpenAiChatModel.builder()
            .openAiApi(openAiApi(environment, timeout))
            .defaultOptions(options)
            .retryTemplate(retryTemplate)
            .observationRegistry(observationRegistry)
            .build();
        return ChatClient.builder(model).build();
    }

    /** 설정된 주소와 API 키로 OpenAI에 접속한다. 동기 HTTP 요청의 읽기 제한과 오류 분류기를 함께 설정한다. */
    private static OpenAiApi openAiApi(Environment environment, Duration timeout) {
        var requestFactory = new JdkClientHttpRequestFactory();
        requestFactory.setReadTimeout(timeout);
        return OpenAiApi.builder()
            .baseUrl(environment.getProperty("spring.ai.openai.base-url", "https://api.openai.com"))
            .apiKey(environment.getRequiredProperty("OPENAI_API_KEY"))
            .restClientBuilder(RestClient.builder().requestFactory(requestFactory))
            .responseErrorHandler(openAiResponseErrorHandler())
            .build();
    }
}
