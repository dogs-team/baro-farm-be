package com.barofarm.product.inventory.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.barofarm.product.inventory.application.dto.request.InventoryCancelCommand;
import com.barofarm.product.inventory.domain.Inventory;
import com.barofarm.product.inventory.domain.InventoryRepository;
import com.barofarm.product.inventory.domain.InventoryReservation;
import com.barofarm.product.inventory.domain.InventoryReservationRepository;
import com.barofarm.product.inventory.domain.InventoryReservationStatus;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class InventoryServiceTest {

    private final InventoryRepository inventoryRepository = mock(InventoryRepository.class);
    private final InventoryReservationRepository reservationRepository =
        mock(InventoryReservationRepository.class);
    private final InventoryService inventoryService =
        new InventoryService(inventoryRepository, reservationRepository);

    private Inventory inventory;
    private InventoryReservation reservation;
    private UUID orderId;

    @BeforeEach
    void setUp() {
        inventory = Inventory.of(UUID.randomUUID(), 10L, 1);
        orderId = UUID.randomUUID();
        reservation = InventoryReservation.of(orderId, 2L);
        inventory.addInventoryReservation(reservation);
        inventory.markReserve(2L);
        when(reservationRepository.findAllByOrderId(orderId)).thenReturn(List.of(reservation));
    }

    @Test
    void cancelConfirmedReservationRestoresInventoryOnlyOnce() {
        inventory.confirm(2L);
        reservation.confirm();

        inventoryService.cancelInventory(new InventoryCancelCommand(orderId));

        assertThat(inventory.getQuantity()).isEqualTo(10L);
        assertThat(inventory.getReservedQuantity()).isZero();
        assertThat(reservation.getInventoryReservationStatus()).isEqualTo(InventoryReservationStatus.CANCELED);

        inventoryService.cancelInventory(new InventoryCancelCommand(orderId));

        assertThat(inventory.getQuantity()).isEqualTo(10L);
    }

    @Test
    void cancelReservedReservationReleasesReservedQuantity() {
        inventoryService.cancelInventory(new InventoryCancelCommand(orderId));

        assertThat(inventory.getQuantity()).isEqualTo(10L);
        assertThat(inventory.getReservedQuantity()).isZero();
        assertThat(reservation.getInventoryReservationStatus()).isEqualTo(InventoryReservationStatus.CANCELED);
    }
}
