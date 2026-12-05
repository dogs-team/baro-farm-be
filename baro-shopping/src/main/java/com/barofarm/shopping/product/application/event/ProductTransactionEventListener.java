package com.barofarm.shopping.product.application.event;

import com.barofarm.shopping.product.event.ProductEvent;
import com.barofarm.shopping.product.infrastructure.kafka.ProductEventProducer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Slf4j
@Component
@RequiredArgsConstructor
public class ProductTransactionEventListener {
    private final ProductEventProducer producer;

    // 분류 경로는 상품 트랜잭션 안에서 확정하고, 커밋된 스냅샷만 Kafka로 보낸다.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleProductTransactionEvent(ProductEvent event) {
        producer.send(event);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_ROLLBACK)
    public void handleProductTransactionRollback(ProductEvent event) {
        log.warn("상품 이벤트 롤백: {} {}", event.getData().getProductId(), event.getType());
    }
}
