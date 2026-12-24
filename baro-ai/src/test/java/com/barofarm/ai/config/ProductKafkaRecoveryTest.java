package com.barofarm.ai.config;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.barofarm.ai.search.consumer.ProductEventConsumer;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.repository.ProductSearchRepository;
import com.barofarm.ai.search.service.ProductIndexService;
import com.barofarm.ai.search.service.ProductIngredientIndexer;
import com.github.dockerjava.api.command.InspectContainerResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.kafka.support.KafkaHeaders;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** 별도 브로커에서 실제 상품 리스너의 저장 결과와 실패 메시지, 다음 읽기 위치를 함께 확인한다. */
@Testcontainers
class ProductKafkaRecoveryTest {
    private static final TopicPartition INPUT = new TopicPartition("product-events", 0);
    private static final List<TopicPartition> FAILURE_TOPICS = List.of(
        new TopicPartition("product-events-dlt", 0), new TopicPartition("product-events.DLT", 0));

    private static final class Broker extends GenericContainer<Broker> {
        Broker() {
            super("confluentinc/cp-kafka:7.6.0");
        }

        @Override
        protected void containerIsStarting(InspectContainerResponse info) {
            // Docker가 포트를 배정한 후에야 호스트에서 사용할 브로커 주소를 알 수 있다.
            copyFileToContainer(Transferable.of(getHost() + ":" + getMappedPort(9092)), "/tmp/broker-address");
        }
    }

    @Container
    static final Broker BROKER = new Broker().withExposedPorts(9092)
        .withEnv("CLUSTER_ID", "MkU3OEVBNTcwNTJENDM2Qg")
        .withEnv("KAFKA_PROCESS_ROLES", "broker,controller")
        .withEnv("KAFKA_NODE_ID", "1")
        .withEnv("KAFKA_CONTROLLER_QUORUM_VOTERS", "1@localhost:29093")
        .withEnv("KAFKA_LISTENERS", "INTERNAL://:29092,EXTERNAL://:9092,CONTROLLER://:29093")
        .withEnv("KAFKA_LISTENER_SECURITY_PROTOCOL_MAP", "INTERNAL:PLAINTEXT,EXTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT")
        .withEnv("KAFKA_INTER_BROKER_LISTENER_NAME", "INTERNAL")
        .withEnv("KAFKA_CONTROLLER_LISTENER_NAMES", "CONTROLLER")
        .withEnv("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "1")
        .withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0")
        .withEnv("KAFKA_HEAP_OPTS", "-Xmx512m -Xms256m")
        .withCommand("bash", "-ec", """
            until test -s /tmp/broker-address; do sleep 0.1; done
            export KAFKA_ADVERTISED_LISTENERS="INTERNAL://localhost:29092,EXTERNAL://$(cat /tmp/broker-address)"
            exec /etc/confluent/docker/run
            """)
        .waitingFor(Wait.forListeningPort());

    private static String servers;

    @BeforeAll
    static void createTopics() throws Exception {
        servers = BROKER.getHost() + ":" + BROKER.getMappedPort(9092);
        try (var admin = Admin.create(Map.of("bootstrap.servers", servers))) {
            admin.createTopics(List.of(new NewTopic(INPUT.topic(), 1, (short) 1),
                new NewTopic(FAILURE_TOPICS.getFirst().topic(), 1, (short) 1),
                new NewTopic(FAILURE_TOPICS.getLast().topic(), 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
        }
    }

    enum Scenario {
        MISSING_TYPE, MALFORMED
    }

    private final Set<String> saved = ConcurrentHashMap.newKeySet();

    @ParameterizedTest
    @EnumSource(Scenario.class)
    @DisplayName("정상 상품 사이에 오류가 있어도 앞뒤 상품을 저장하고 같은 그룹에서 이어 읽는다")
    void recoversMiddleRecord(Scenario scenario) throws Exception {
        String group = UUID.randomUUID().toString();
        byte[] middle = scenario == Scenario.MALFORMED ? "{".getBytes(UTF_8) : product("B", "null");
        long failure = sendBatch(middle);
        try (var reader = reader(group)) {
            reader.assign(FAILURE_TOPICS);
            var start = reader.endOffsets(FAILURE_TOPICS);
            start.forEach(reader::seek);
            reader.commitSync(Map.of(INPUT, new OffsetAndMetadata(failure - 1)));
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "spring.kafka.bootstrap-servers", servers, "spring.kafka.consumer.group-id", group)));
                context.getBeanFactory().registerSingleton("meters", new SimpleMeterRegistry());
                context.getBeanFactory().registerSingleton("index", indexService());
                context.register(KafkaConsumerConfig.class, KafkaDeadLetterConfig.class, ProductEventConsumer.class);
                context.refresh();
                await().atMost(Duration.ofSeconds(25)).untilAsserted(() -> {
                    assertThat(saved).containsExactlyInAnyOrder("A", "C");
                    assertThat(reader.committed(Set.of(INPUT)).get(INPUT).offset()).isEqualTo(failure + 2);
                });
            }
            inspectFailures(reader, start, failure, middle);
        }
        try (var resumed = reader(group)) {
            resumed.assign(List.of(INPUT));
            long committed = resumed.committed(Set.of(INPUT)).get(INPUT).offset();
            long position = resumed.position(INPUT, Duration.ofSeconds(10));
            System.out.printf("%s 입력 위치 %d, 커밋 위치 %d, 같은 그룹 재개 위치 %d%n",
                scenario, failure, committed, position);
            assertThat(committed).isEqualTo(failure + 2);
            assertThat(position).isEqualTo(committed);
        }
    }

    private KafkaConsumer<String, byte[]> reader(String group) {
        return new KafkaConsumer<>(Map.<String, Object>of("bootstrap.servers", servers, "group.id", group,
            "enable.auto.commit", false, "auto.offset.reset", "none"), new StringDeserializer(),
            new ByteArrayDeserializer());
    }

    /** 전송 대상은 정하지 않고 문서와 라이브러리의 두 토픽을 모두 관측한다. */
    private void inspectFailures(KafkaConsumer<String, byte[]> reader, Map<TopicPartition, Long> start,
                                 long failure, byte[] middle) {
        var end = reader.endOffsets(FAILURE_TOPICS);
        for (var topic : FAILURE_TOPICS) {
            long count = end.get(topic) - start.get(topic);
            System.out.printf("입력 위치 %d, %s 발행 %d건%n", failure, topic.topic(), count);
        }
        while (FAILURE_TOPICS.stream().anyMatch(topic -> reader.position(topic) < end.get(topic))) {
            var records = reader.poll(Duration.ofSeconds(5));
            assertThat(records.isEmpty()).isFalse();
            for (var record : records) {
                assertThat(record.key()).isEqualTo("B");
                var original = record.headers().lastHeader(KafkaHeaders.DLT_ORIGINAL_OFFSET);
                assertThat(ByteBuffer.wrap(original.value()).getLong()).isEqualTo(failure);
                System.out.printf("입력 위치 %d, %s 원문 바이트 일치 %b%n",
                    failure, record.topic(), Arrays.equals(record.value(), middle));
            }
        }
    }

    private ProductIndexService indexService() {
        var repository = mock(ProductSearchRepository.class);
        doAnswer(invocation -> {
            List<ProductDocument> documents = invocation.getArgument(0);
            documents.forEach(doc -> saved.add(doc.getProductName()));
            return documents;
        }).when(repository).saveAll(any());
        return new ProductIndexService(repository, mock(ProductIngredientIndexer.class));
    }

    private long sendBatch(byte[] middle) throws Exception {
        try (var producer = new KafkaProducer<>(Map.<String, Object>of("bootstrap.servers", servers),
                new StringSerializer(), new ByteArraySerializer())) {
            producer.send(new ProducerRecord<>(INPUT.topic(), "A", product("A", "\"PRODUCT_CREATED\"")));
            var failed = producer.send(new ProducerRecord<>(INPUT.topic(), "B", middle));
            producer.send(new ProducerRecord<>(INPUT.topic(), "C", product("C", "\"PRODUCT_CREATED\""))).get();
            return failed.get().offset();
        }
    }

    private byte[] product(String name, String type) {
        return """
            {"type":%s,"data":{"productId":"%s","productName":"%s"}}
            """.formatted(type, UUID.randomUUID(), name).getBytes(UTF_8);
    }
}
