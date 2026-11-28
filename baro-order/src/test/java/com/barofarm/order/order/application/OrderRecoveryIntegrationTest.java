package com.barofarm.order.order.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import com.barofarm.order.order.application.dto.request.OrderCreateCommand;
import com.barofarm.order.order.application.dto.response.OrderCreateInfo;
import com.barofarm.order.order.domain.Order;
import com.barofarm.order.order.domain.OrderItemRepository;
import com.barofarm.order.order.domain.OrderOutboxEventRepository;
import com.barofarm.order.order.domain.OrderRepository;
import com.barofarm.order.order.domain.OrderStatus;
import com.barofarm.order.order.infrastructure.OrderJpaRepository;
import com.barofarm.order.order.infrastructure.OrderOutboxEventJpaRepository;
import com.barofarm.order.order.infrastructure.OrderOutboxEventRepositoryAdapter;
import com.barofarm.order.order.infrastructure.OrderRepositoryAdapter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=create-drop", "spring.cloud.config.enabled=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = OrderRecoveryIntegrationTest.Config.class)
@Testcontainers(disabledWithoutDocker = true)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OrderRecoveryIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Configuration
    @EntityScan(basePackageClasses = Order.class)
    @EnableJpaRepositories(basePackageClasses = OrderJpaRepository.class)
    @EnableJpaAuditing
    @Import({OrderRepositoryAdapter.class, OrderOutboxEventRepositoryAdapter.class})
    static class Config {
        @Bean
        OrderService orderService(OrderRepository orders, OrderOutboxEventRepository outbox) {
            return new OrderService(orders, mock(OrderItemRepository.class), outbox, new ObjectMapper());
        }
    }

    @Autowired
    private OrderService service;
    @Autowired
    private OrderJpaRepository orders;
    @Autowired
    private OrderOutboxEventJpaRepository outbox;
    @Autowired
    private PlatformTransactionManager transactions;

    @Test
    void rollbackRemovesBothFailureAndOutbox() {
        OrderCreateCommand command =
            new OrderCreateCommand("name", "phone", "a@b.com", "zip", "address", "detail", "", List.of());
        OrderCreateInfo created = service.createOrder(java.util.UUID.randomUUID(), command);
        long before = outbox.count();
        TransactionTemplate tx = new TransactionTemplate(transactions);
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            service.failAndEnqueueInventoryCancelIfPending(created.orderId());
            throw new IllegalStateException("simulate transaction failure");
        }));
        assertEquals(OrderStatus.PENDING, orders.findById(created.orderId()).orElseThrow().getStatus());
        assertEquals(before, outbox.count());
    }
}
