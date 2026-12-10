package com.barofarm.ai.common.ingredient.delta;

import java.util.concurrent.ArrayBlockingQueue;
import org.springframework.stereotype.Component;

/** One wake suffices for any number of durable changes in the local app. */
@Component
class AliasChangeSignal {
    private final ArrayBlockingQueue<Boolean> pending = new ArrayBlockingQueue<>(1);

    void changed() {
        pending.offer(true);
    }

    void awaitChange() throws InterruptedException {
        pending.take();
    }
}
