package com.barofarm.ai.event.model;

import com.barofarm.log.history.model.HistoryEventType;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 주문 행동을 상품별 로그로 저장할 때 읽는 Kafka 이벤트.
 *
 * @param event 취향 점수를 정할 주문 행동 종류
 * @param ts 주문 행동이 발생한 시각
 * @param userId 주문한 사용자 ID
 * @param payload 주문 한 건과 거기에 포함된 상품 행
 */
public record OrderLogEvent(
    HistoryEventType event,
    OffsetDateTime ts,
    UUID userId,
    OrderEventData payload) {

    /** 주문 단위의 본문. orderId는 로그 추적에 쓰고, orderItems의 각 행을 별도 행동 문서로 저장한다. */
    public record OrderEventData(
        UUID orderId,
        List<OrderItemData> orderItems
    ) {
        // 상류는 수량·카테고리 코드도 보내지만 받지 않는다 — 둘 다 저장만 되고 읽는 곳이 없어 2026-09-07에 뺐다.
        // 근거: docs/audits/cross-cutting/003-stale-comments-and-write-only-fields.md
        /** 주문 한 행의 상품 ID와 당시 상품명. 같은 상품이 여러 행에 있어도 행별로 기록한다. */
        public record OrderItemData(
            UUID productId,
            String productName
        ) { }
    }
}
