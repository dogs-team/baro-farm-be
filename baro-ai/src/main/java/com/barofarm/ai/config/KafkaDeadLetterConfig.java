package com.barofarm.ai.config;

import com.barofarm.ai.search.dto.ProductEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.support.serializer.JsonSerializer;

/**
 * 처리에 실패한 상품 이벤트를 나중에 다시 읽을 수 있도록 원래 토픽 이름에 {@code .DLT}를 붙여 발행한다.
 * JSON을 읽지 못한 경우에는 원본을 복구할 수 있도록 받은 바이트를 그대로 보낸다.
 */
@Slf4j
@Configuration
public class KafkaDeadLetterConfig {

    /** Kafka 클러스터 접속 주소 */
    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    /** 실패한 이벤트를 다시 발행할 공통 설정을 만든다. 메시지 값이 원본 바이트인지 객체인지에 따라 직렬화기를 받는다. */
    private Map<String, Object> producerConfig(Class<?> valueSerializer) {
        Map<String, Object> config = new HashMap<>();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, valueSerializer);
        // 전송을 다시 시도할 때 같은 메시지가 중복 저장되지 않도록 한다.
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        return config;
    }

    /** 객체로 바꾸는 데 성공한 메시지를 DLT로 보낼 때 쓴다. */
    @Bean
    public KafkaTemplate<String, Object> deadLetterJsonTemplate() {
        var config = producerConfig(JsonSerializer.class);
        // DLT 재처리 소비자가 읽는 타입 헤더는 Java 패키지 이동 전의 값으로 유지한다.
        config.put(JsonSerializer.TYPE_MAPPINGS,
            "com.barofarm.ai.search.infrastructure.event.ProductEvent:" + ProductEvent.class.getName());
        return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(config));
    }

    /** 형식이 깨져 객체로 못 바꾼 메시지의 바이트 원문을 그대로 DLT로 보낼 때 쓴다. */
    @Bean
    public KafkaTemplate<String, byte[]> deadLetterByteTemplate() {
        return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(producerConfig(ByteArraySerializer.class)));
    }

    /** 처리하지 못한 상품 이벤트를 별도 토픽으로 보내고, 발행 중 예외가 발생하면 로그에 남긴다. */
    @Bean
    public ConsumerRecordRecoverer deadLetterRecoverer(
        KafkaTemplate<String, Object> deadLetterJsonTemplate,
        KafkaTemplate<String, byte[]> deadLetterByteTemplate,
        MeterRegistry meterRegistry
    ) {
        Map<Class<?>, KafkaOperations<?, ?>> templates = new java.util.LinkedHashMap<>();
        templates.put(byte[].class, deadLetterByteTemplate);
        templates.put(Object.class, deadLetterJsonTemplate);

        DeadLetterPublishingRecoverer publisher = new DeadLetterPublishingRecoverer(templates);

        return (record, exception) -> {
            // 발행 전에 집계하므로 전송에 실패한 메시지도 이 수치에 포함된다.
            Counter.builder("kafka.records.dead_lettered")
                .tag("topic", record.topic())
                .description("재시도를 다 쓰고 DLT로 옮긴 메시지 수")
                .register(meterRegistry)
                .increment();

            log.error("재시도를 다 써 메시지를 {}.DLT로 옮깁니다. partition={}, offset={}, 원인={}",
                record.topic(), record.partition(), record.offset(), exception.getMessage(), exception);

            try {
                publisher.accept(record, exception);
            } catch (Exception e) {
                // 같은 이벤트에서 처리가 멈추지 않도록 발행 오류를 기록하고 반환한다.
                log.error("DLT 발행까지 실패했습니다. topic={}, offset={}", record.topic(), record.offset(), e);
            }
        };
    }
}
