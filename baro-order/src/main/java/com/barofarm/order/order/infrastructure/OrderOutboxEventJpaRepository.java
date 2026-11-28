package com.barofarm.order.order.infrastructure;

import com.barofarm.order.order.domain.OrderOutboxEvent;
import com.barofarm.order.order.domain.OrderOutboxStatus;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderOutboxEventJpaRepository extends JpaRepository<OrderOutboxEvent, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from OrderOutboxEvent e where e.id = :id")
    Optional<OrderOutboxEvent> findByIdForUpdate(@Param("id") UUID id);

    List<OrderOutboxEvent> findTop100ByStatusOrderByCreatedAtAsc(OrderOutboxStatus status);
    List<OrderOutboxEvent> findTop100ByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
        OrderOutboxStatus status,
        LocalDateTime cutoff
    );
}
