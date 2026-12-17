package com.barofarm.ai.ingredient.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.barofarm.ai.ingredient.service.AliasChangeSignal;
import com.barofarm.ai.ingredient.service.IngredientAliasUpdateService;
import com.barofarm.ai.ingredient.service.PublishedIngredientAliases;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class AliasChangeListenerTest {
    @Test
    @Timeout(5)
    @DisplayName("대기 전에 여러 번 알림이 오면 한 번만 깨어나고 다음 알림을 기다린다")
    void mergesNotificationsReceivedBeforeWaiting() throws Exception {
        var signal = new AliasChangeSignal();
        signal.changed();
        signal.changed();
        signal.awaitChange();

        var nextChange = new FutureTask<>(() -> {
            signal.awaitChange();
            return true;
        });
        Thread.ofPlatform().daemon().start(nextChange);
        try {
            assertThatThrownBy(() -> nextChange.get(200, TimeUnit.MILLISECONDS))
                .isInstanceOf(TimeoutException.class);

            signal.changed();
            assertThat(nextChange.get(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            nextChange.cancel(true);
        }
    }

    @Test
    @DisplayName("처리를 마치면 알림을 기다리고 실패하면 새 알림 없이 재시도한다")
    void sleepsThroughOldPollingIntervalsAndRetriesOnlyAfterFailedWork() throws Exception {
        var updater = mock(IngredientAliasUpdateService.class);
        var serving = mock(PublishedIngredientAliases.class);
        when(updater.runOnce()).thenReturn(false).thenThrow(new IllegalStateException("temporary"))
            .thenReturn(true, false);
        var signal = new AliasChangeSignal();
        var listener = new AliasChangeListener(signal, updater, serving);
        listener.start();
        try {
            verify(updater, timeout(5000)).runOnce();
            verify(serving, timeout(5000).times(2)).refresh();
            verify(serving, after(11000).times(2)).refresh();
            verify(updater).runOnce();
            signal.changed();
            verify(updater, timeout(15000).atLeast(4)).runOnce();
            verify(serving, atLeast(3)).refresh();
        } finally {
            listener.stop();
        }
    }
}
