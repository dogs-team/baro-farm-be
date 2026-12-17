package com.barofarm.ai.config;

import com.barofarm.ai.event.model.ReviewEvent;
import com.barofarm.ai.search.dto.ProductEvent;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.util.backoff.FixedBackOff;

/** 상품 이벤트는 묶어서 색인하고 리뷰 이벤트는 별도 그룹에서 읽도록 설정한다. */
@Configuration
@EnableKafka
public class KafkaConsumerConfig {

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    @Value("${spring.kafka.consumer.group-id}")
    private String groupId;

    private final ConsumerRecordRecoverer deadLetterRecoverer;

    public KafkaConsumerConfig(ConsumerRecordRecoverer deadLetterRecoverer) {
        this.deadLetterRecoverer = deadLetterRecoverer;
    }

    // 상품마다 재료명 추출이 오래 걸릴 수 있어 한 번에 읽는 수를 줄이고 다음 조회까지 15분을 허용한다.
    private static final int PRODUCT_MAX_POLL_RECORDS = 5;
    private static final int PRODUCT_MAX_POLL_INTERVAL_MS = 900_000;
    private static final long RETRY_INTERVAL_MS = 1_000L;
    private static final long MAX_RETRIES = 2L;

    /** 상품 이벤트를 읽을 때 저장된 읽기 위치가 없으면 새로 들어오는 메시지부터 처리한다. */
    @Bean
    public ConsumerFactory<String, ProductEvent> productEventConsumerFactory() {
        Map<String, Object> config = new HashMap<>();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, PRODUCT_MAX_POLL_RECORDS);
        config.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, PRODUCT_MAX_POLL_INTERVAL_MS);

        // 쇼핑 서비스와 상품 이벤트 클래스의 패키지가 달라 발신자가 보낸 클래스 이름을 사용하지 않는다.
        var deserializer = new JsonDeserializer<>(ProductEvent.class);
        deserializer.setRemoveTypeHeaders(true);
        deserializer.setUseTypeHeaders(false);

        return new DefaultKafkaConsumerFactory<>(
            config, new StringDeserializer(), new ErrorHandlingDeserializer<>(deserializer));
    }

    /** 재시도 가능한 상품 처리 오류가 반복되면 실패 메시지를 별도 토픽으로 보내도록 요청한다. */
    private CommonErrorHandler retryingErrorHandler() {
        return new DefaultErrorHandler(deadLetterRecoverer, new FixedBackOff(RETRY_INTERVAL_MS, MAX_RETRIES));
    }

    /** 일괄 저장에 실패하면 리스너가 저장하려던 묶음의 첫 위치를 오류 처리기에 전달한다. */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, ProductEvent> productEventListenerContainerFactory() {
        ConcurrentKafkaListenerContainerFactory<String, ProductEvent> factory =
            new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(productEventConsumerFactory());
        factory.setBatchListener(true);
        factory.setCommonErrorHandler(retryingErrorHandler());
        return factory;
    }

    /**
     * 리뷰 이벤트(ReviewEvent) 수신용 ConsumerFactory 빈을 등록합니다.
     */
    @Bean
    public ConsumerFactory<String, ReviewEvent> reviewEventConsumerFactory() {
        Map<String, Object> config = new HashMap<>();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ConsumerConfig.GROUP_ID_CONFIG, groupId + "-review");
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");

        JsonDeserializer<ReviewEvent> deserializer = new JsonDeserializer<>(ReviewEvent.class);
        deserializer.setRemoveTypeHeaders(true);
        deserializer.setUseTypeHeaders(false);
        deserializer.addTrustedPackages("*");

        return new DefaultKafkaConsumerFactory<>(config, new StringDeserializer(), deserializer);
    }

    /**
     * 리뷰 이벤트 리스너 컨테이너 팩토리.
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, ReviewEvent> reviewEventListenerContainerFactory() {
        ConcurrentKafkaListenerContainerFactory<String, ReviewEvent> factory =
            new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(reviewEventConsumerFactory());
        return factory;
    }
}
