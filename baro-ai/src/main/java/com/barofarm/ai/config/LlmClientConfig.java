package com.barofarm.ai.config;

import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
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
 * 상품 재료명 추출·레시피 추천·리뷰 요약에 OpenAI를 사용한다.
 * 사용자가 기다리는 레시피 요청에는 읽기 제한 3초와 단일 시도를 적용한다.
 * 배치 클라이언트는 읽기 제한 30초를 사용하며 일시적 실패 시 최대 세 번 시도한다.
 */
@Configuration
public class LlmClientConfig {

    static final String RECIPE_MODEL = "gpt-6-luna";

    /** 배치 요청에서 응답을 읽을 때 기다리는 시간 */
    private static final Duration BATCH_CALL_TIMEOUT = Duration.ofSeconds(30);

    /** 배치 호출에서 첫 요청을 포함해 시도할 수 있는 횟수 */
    private static final int BATCH_RETRY_ATTEMPTS = 3;

    /** 첫 번째 재시도 전 초기 대기 시간 (1.0초) */
    private static final double RETRY_INITIAL_DELAY_SECONDS = 1.0;

    /** 재시도할 때마다 두 배로 늘어나는 대기 시간의 상한 */
    private static final double RETRY_MAX_DELAY_SECONDS = 10.0;

    /** 모델의 응답을 읽을 때 적용한다. 장바구니 조회나 상품 검색 시간은 포함하지 않는다. */
    private static final Duration INTERACTIVE_CALL_TIMEOUT = Duration.ofSeconds(3);

    /** 사용자가 기다리는 레시피 호출용 빈. 짧은 읽기 제한을 적용하고 한 번만 시도한다. */
    @Bean("interactiveChatClient")
    ChatClient openAiInteractiveChatClient(
        Environment environment, ObservationRegistry observationRegistry
    ) {
        return openAiChatClient(environment, observationRegistry,
            INTERACTIVE_CALL_TIMEOUT, RetryTemplate.builder().maxAttempts(1).build());
    }

    /** 상품 재료 판정과 리뷰 요약에 사용한다. 클라이언트를 따로 지정하지 않으면 이 설정을 사용한다. */
    @Bean({"recommendationBatchChatClient", "chatClient"})
    @Primary
    ChatClient openAiBatchChatClient(
        Environment environment, ObservationRegistry observationRegistry
    ) {
        return openAiChatClient(environment, observationRegistry, BATCH_CALL_TIMEOUT, openAiBatchRetry());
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
            .model(RECIPE_MODEL)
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
