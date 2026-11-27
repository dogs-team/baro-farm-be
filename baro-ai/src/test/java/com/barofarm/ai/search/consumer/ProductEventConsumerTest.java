package com.barofarm.ai.search.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.barofarm.ai.search.dto.ProductEvent;
import com.barofarm.ai.search.dto.ProductIndexRequest;
import com.barofarm.ai.search.service.ProductIndexService;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.kafka.listener.BatchListenerFailedException;

/** 상품 변경을 저장하는 순서와 실패 시 리스너가 보고하는 이벤트 위치를 확인한다. */
class ProductEventConsumerTest {

    private ProductIndexService indexService;
    private ProductEventConsumer consumer;

    @BeforeEach
    void setUp() {
        indexService = mock(ProductIndexService.class);
        consumer = new ProductEventConsumer(indexService);
    }

    @Test
    @DisplayName("생성·수정 이벤트 3개는 indexProducts 1회로 모아서 색인한다")
    void createdAndUpdated_areBatched() {
        consumer.onMessages(List.of(
            event(ProductEvent.ProductEventType.PRODUCT_CREATED, "사과"),
            event(ProductEvent.ProductEventType.PRODUCT_UPDATED, "배"),
            event(ProductEvent.ProductEventType.PRODUCT_CREATED, "감귤")));

        assertThat(onlySavedBatch()).extracting(ProductIndexRequest::productName).containsExactly("사과", "배", "감귤");
    }

    @Test
    void shoppingCategorySurvivesEventIndexing() {
        var data = new ProductEvent.ProductEventData(UUID.randomUUID(), "농가 비법 양념", UUID.randomUUID(),
            "KETCHUP", "양념", 1000L, "ON_SALE", null, List.of("FOOD", "SAUCE", "KETCHUP"),
            "SAUCE", true);
        consumer.onMessages(List.of(new ProductEvent(ProductEvent.ProductEventType.PRODUCT_UPDATED, data)));
        var value = onlySavedBatch().getFirst();
        assertThat(value.productCategoryPathCodes()).isEqualTo(data.productCategoryPathCodes());
        assertThat(value.productShelfCode()).isEqualTo(data.productShelfCode());
        assertThat(value.categoryResolved()).isTrue();
    }

    @Test
    @DisplayName("같은 상품의 생성 → 삭제 순서에서 색인이 삭제보다 먼저 나간다")
    void delete_flushesPendingFirst() {
        UUID id = UUID.randomUUID();
        consumer.onMessages(List.of(
            event(ProductEvent.ProductEventType.PRODUCT_CREATED, "사과", id),
            event(ProductEvent.ProductEventType.PRODUCT_DELETED, "사과", id),
            event(ProductEvent.ProductEventType.PRODUCT_CREATED, "배")));

        InOrder order = inOrder(indexService);
        order.verify(indexService).indexProducts(anyList());   // 사과
        order.verify(indexService).deleteProduct(id);
        order.verify(indexService).indexProducts(anyList());   // 배
    }

    @Test
    @DisplayName("본문이 없는 이벤트는 건너뛰고 나머지는 처리한다")
    void nullEvents_areSkipped() {
        consumer.onMessages(Arrays.asList(null, event(ProductEvent.ProductEventType.PRODUCT_CREATED, "사과")));

        verify(indexService, times(1)).indexProducts(anyList());
        verify(indexService, never()).deleteProduct(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("마지막 묶음 저장에 실패하면 그 묶음의 첫 이벤트 위치를 알린다")
    void indexFailure_carriesFirstPendingIndex() {
        UUID deleted = UUID.randomUUID();
        doThrow(new RuntimeException("es down")).when(indexService).indexProducts(anyList());

        var thrown = assertThrows(BatchListenerFailedException.class, () -> consumer.onMessages(List.of(
            event(ProductEvent.ProductEventType.PRODUCT_DELETED, "무", deleted),
            event(ProductEvent.ProductEventType.PRODUCT_CREATED, "사과"),
            event(ProductEvent.ProductEventType.PRODUCT_CREATED, "배"))));
        assertThat(thrown.getIndex()).isEqualTo(1);
        assertThat(thrown).hasCauseInstanceOf(RuntimeException.class);
        verify(indexService).deleteProduct(deleted);
    }

    @Test
    @DisplayName("삭제 직전 저장에 실패하면 빈 이벤트를 포함한 원래 목록에서 묶음의 시작 위치를 알린다")
    void reportsFirstPendingIndexAndStopsBeforeDelete() {
        var failure = new IllegalStateException("es down");
        doThrow(failure).when(indexService).indexProducts(anyList());
        var events = Arrays.asList(
            new ProductEvent(ProductEvent.ProductEventType.PRODUCT_CREATED, null),
            event(ProductEvent.ProductEventType.PRODUCT_UPDATED, "사과"),
            null,
            event(ProductEvent.ProductEventType.PRODUCT_CREATED, "배"),
            event(ProductEvent.ProductEventType.PRODUCT_DELETED, "무"));

        var thrown = assertThrows(BatchListenerFailedException.class, () -> consumer.onMessages(events));

        assertThat(thrown.getCause()).isSameAs(failure);
        assertThat(thrown.getIndex()).isEqualTo(1);
        verify(indexService, never()).deleteProduct(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("삭제에 실패하면 삭제 이벤트의 위치를 알리고 이후 상품은 저장하지 않는다")
    void deleteFailure_carriesRecordIndex() {
        UUID broken = UUID.randomUUID();
        doThrow(new RuntimeException("es down")).when(indexService).deleteProduct(broken);

        var thrown = assertThrows(BatchListenerFailedException.class, () -> consumer.onMessages(List.of(
            event(ProductEvent.ProductEventType.PRODUCT_CREATED, "사과"),
            event(ProductEvent.ProductEventType.PRODUCT_DELETED, "무", broken),
            event(ProductEvent.ProductEventType.PRODUCT_CREATED, "배"))));
        assertThat(thrown.getIndex()).isEqualTo(1);
        assertThat(onlySavedBatch()).extracting(ProductIndexRequest::productName).containsExactly("사과");
    }

    @Test
    @DisplayName("종류가 없는 이벤트 앞의 정상 상품만 저장한 뒤 잘못된 이벤트 위치를 알린다")
    void savesFirstProductBeforeReportingMissingType() {
        var failure = assertThrows(BatchListenerFailedException.class,
            () -> consumer.onMessages(batchWithMissingType()));

        assertThat(failure.getIndex()).isEqualTo(1);
        assertThat(onlySavedBatch()).extracting(ProductIndexRequest::productName).containsExactly("사과");
    }

    @Test
    @DisplayName("종류가 없는 이벤트 앞에서 저장이 실패하면 첫 미저장 위치를 알린다")
    void reportsFirstPositionWhenSavingFirstProductFails() {
        var error = new IllegalStateException("색인 저장 실패");
        doThrow(error).when(indexService).indexProducts(anyList());

        var failure = assertThrows(BatchListenerFailedException.class,
            () -> consumer.onMessages(batchWithMissingType()));

        assertThat(failure.getIndex()).isZero();
        assertThat(failure.getCause()).isSameAs(error);
        assertThat(onlySavedBatch()).extracting(ProductIndexRequest::productName).containsExactly("사과");
    }

    private List<ProductEvent> batchWithMissingType() {
        return List.of(
            event(ProductEvent.ProductEventType.PRODUCT_CREATED, "사과"),
            new ProductEvent(null, event(ProductEvent.ProductEventType.PRODUCT_CREATED, "배").data()),
            event(ProductEvent.ProductEventType.PRODUCT_CREATED, "포도"));
    }

    private List<ProductIndexRequest> onlySavedBatch() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ProductIndexRequest>> captor = ArgumentCaptor.forClass(List.class);
        verify(indexService, times(1)).indexProducts(captor.capture());
        return captor.getValue();
    }

    private static ProductEvent event(ProductEvent.ProductEventType type, String name) {
        return event(type, name, UUID.randomUUID());
    }

    private static ProductEvent event(ProductEvent.ProductEventType type, String name, UUID id) {
        return new ProductEvent(type, new ProductEvent.ProductEventData(
            id, name, null, "AGRI_X", "과일", 1000L, "ON_SALE", null));
    }
}
