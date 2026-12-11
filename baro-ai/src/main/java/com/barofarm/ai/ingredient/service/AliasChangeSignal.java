package com.barofarm.ai.ingredient.service;

import java.util.concurrent.ArrayBlockingQueue;
import org.springframework.stereotype.Component;

/** 변경 내역은 저장소에 남으므로 여러 알림이 쌓여도 처리 스레드를 한 번만 깨운다. */
@Component
public class AliasChangeSignal {
    private final ArrayBlockingQueue<Boolean> pending = new ArrayBlockingQueue<>(1);

    public void changed() {
        pending.offer(true);
    }

    public void awaitChange() throws InterruptedException {
        pending.take();
    }
}
