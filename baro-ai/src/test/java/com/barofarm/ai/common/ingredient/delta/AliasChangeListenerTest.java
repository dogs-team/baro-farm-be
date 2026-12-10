package com.barofarm.ai.common.ingredient.delta;

import static org.mockito.Mockito.after;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.barofarm.ai.common.ingredient.PublishedIngredientAliases;
import org.junit.jupiter.api.Test;

class AliasChangeListenerTest {
    @Test
    void sleepsThroughOldPollingIntervalsAndRetriesOnlyAfterFailedWork() throws Exception {
        var updater = mock(IngredientAliasUpdater.class);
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
