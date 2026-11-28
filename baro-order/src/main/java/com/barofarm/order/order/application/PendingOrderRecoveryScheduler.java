package com.barofarm.order.order.application;

import com.barofarm.order.order.domain.Order;
import com.barofarm.order.order.domain.OrderRepository;
import com.barofarm.order.order.domain.OrderStatus;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class PendingOrderRecoveryScheduler {
    private final OrderRepository orderRepository;
    private final OrderService orderService;

    @Value("${order.recovery.timeout-seconds:120}")
    private long timeoutSeconds;

    @Scheduled(fixedDelayString = "${order.recovery.interval-ms:10000}")
    public void recover() {
        List<Order> orders = orderRepository.findTop100ByStatusAndCreatedAtBefore(
            OrderStatus.PENDING, LocalDateTime.now().minusSeconds(timeoutSeconds));
        for (Order order : orders) {
            try {
                orderService.failAndEnqueueInventoryCancelIfPending(order.getId());
            } catch (RuntimeException e) {
                log.error("Pending order recovery failed. orderId={}", order.getId(), e);
            }
        }
    }
}
