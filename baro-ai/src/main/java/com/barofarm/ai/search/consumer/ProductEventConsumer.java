package com.barofarm.ai.search.consumer;

import com.barofarm.ai.search.dto.ProductEvent;
import com.barofarm.ai.search.dto.ProductIndexRequest;
import com.barofarm.ai.search.service.ProductIndexService;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.stereotype.Component;

/** 쇼핑 서비스의 상품 생성, 수정, 삭제 이벤트를 받은 순서대로 검색 문서에 반영한다. */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProductEventConsumer {

    private final ProductIndexService productIndexService;

    /** 생성·수정 요청은 모아서 저장하고, 삭제 이벤트를 만나면 앞선 요청부터 처리한다. */
    @KafkaListener(
        topics = "product-events",
        containerFactory = "productEventListenerContainerFactory"
    )
    public void onMessages(List<ProductEvent> events) {
        var pending = new PendingProducts();
        for (int index = 0; index < events.size(); index++) {
            ProductEvent event = events.get(index);
            if (event == null || event.data() == null) {
                log.warn("[CONSUMER] 본문이 없는 상품 이벤트를 건너뜁니다 - 종류: {}",
                    event == null ? "(레코드 값 없음)" : event.type());
                continue;
            }
            processEvent(event, index, pending);
        }
        pending.save();
    }

    private void processEvent(ProductEvent event, int index, PendingProducts pending) {
        var data = event.data();
        log.debug("[CONSUMER] 상품 이벤트 수신 - 종류: {}, 상품: {} ({})",
            event.type(), data.productName(), data.productId());

        try {
            if (event.type() == null) {
                // 현재 위치를 실패로 알리면 앞선 이벤트는 다시 전달되지 않을 수 있다.
                pending.save();
                throw new IllegalArgumentException("상품 이벤트 종류가 없습니다");
            }
            switch (event.type()) {
                case PRODUCT_CREATED, PRODUCT_UPDATED -> pending.add(toRequest(data), index);
                case PRODUCT_DELETED -> {
                    // 삭제한 상품이 나중에 다시 색인되지 않도록 앞선 생성·수정 요청을 먼저 저장한다.
                    pending.save();
                    productIndexService.deleteProduct(data.productId());
                    log.info("[CONSUMER] 상품 색인 삭제 완료 - 상품: {} ({})", data.productName(), data.productId());
                }
                default -> log.warn("[CONSUMER] 알 수 없는 이벤트 종류 - 종류: {}, 상품 ID: {}",
                    event.type(), data.productId());
            }
        } catch (BatchListenerFailedException failure) {
            // 앞선 저장이 실패했다면 첫 미저장 위치를 유지한다.
            throw failure;
        } catch (Exception failure) {
            log.error("[CONSUMER] Failed to process product event - Type: {}, Product: {} ({}), Error: {}",
                event.type(), data.productName(), data.productId(), failure.getMessage(), failure);
            throw new BatchListenerFailedException("상품 이벤트 처리 실패: " + data.productId(), failure, index);
        }
    }

    /** 함께 저장할 상품과 저장 실패 시 보고할 첫 이벤트 위치를 보관한다. */
    private class PendingProducts {
        private final List<ProductIndexRequest> requests = new ArrayList<>();
        private int firstEventIndex;

        private void add(ProductIndexRequest request, int eventIndex) {
            if (requests.isEmpty()) {
                firstEventIndex = eventIndex;
            }
            requests.add(request);
        }

        /** 일괄 저장에 실패하면 어느 상품까지 저장됐는지 알 수 없어 묶음의 첫 이벤트 위치를 알린다. */
        private void save() {
            if (requests.isEmpty()) {
                return;
            }
            try {
                productIndexService.indexProducts(List.copyOf(requests));
                log.info("[CONSUMER] 상품 색인 완료 - {}건", requests.size());
                requests.clear();
            } catch (Exception failure) {
                log.error("[CONSUMER] Failed to index product batch ({} products, from record {}) - Error: {}",
                    requests.size(), firstEventIndex, failure.getMessage(), failure);
                throw new BatchListenerFailedException("상품 묶음 색인 실패", failure, firstEventIndex);
            }
        }
    }

    private ProductIndexRequest toRequest(ProductEvent.ProductEventData data) {
        return new ProductIndexRequest(
            data.productId(),
            data.productName(),
            data.productCategoryId(),
            data.productCategoryCode(),
            data.productCategoryName(),
            data.price(),
            data.status(),
            data.updatedAt(),
            null,
            data.productCategoryPathCodes(),
            data.productShelfCode(),
            data.categoryResolved());
    }
}
