package com.barofarm.order.order.application;

import com.barofarm.dto.ResponseDto;
import com.barofarm.order.order.application.dto.request.OrderCreateCommand;
import com.barofarm.order.order.application.dto.response.OrderCreateInfo;
import com.barofarm.order.order.infrastructure.rest.InventoryClient;
import com.barofarm.order.order.infrastructure.rest.dto.InventoryReserveRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class OrderOrchestrator {

    private final OrderService orderService;
    private final InventoryClient inventoryClient;

    public ResponseDto<OrderCreateInfo> placeOrder(UUID userId, OrderCreateCommand command){

        OrderCreateInfo orderCreateInfo = orderService.createOrder(userId, command);

        try{
            InventoryReserveRequest reserveRequest = new InventoryReserveRequest(
                orderCreateInfo.orderId(),
                command.items().stream()
                    .map(i -> new InventoryReserveRequest.Item(i.productId(), i.inventoryId(), i.quantity()))
                    .toList()
            );
            inventoryClient.reserveInventory(reserveRequest);

        } catch (Exception e){
            // 예약 실패 또는 응답 유실에 대비해 주문 실패 처리와 재고 취소 요청
            try {
                orderService.failAndEnqueueInventoryCancelIfPending(orderCreateInfo.orderId());
            } catch (Exception recoveryException) {
                e.addSuppressed(recoveryException);
                org.slf4j.LoggerFactory.getLogger(OrderOrchestrator.class)
                    .error("Order compensation registration failed. orderId={}",
                        orderCreateInfo.orderId(), recoveryException);
            }
            throw e;
        }

        orderService.markAwaitingPayment(orderCreateInfo.orderId());
        return ResponseDto.ok(orderCreateInfo);
    }
}
