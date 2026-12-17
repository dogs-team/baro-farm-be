package com.barofarm.ai.ingredient.service;

import java.util.concurrent.ArrayBlockingQueue;
import org.springframework.stereotype.Component;

/** 재료 사전을 갱신할 일이 생기면 대기 중인 스레드를 깨운다. */
@Component
public class AliasChangeSignal {
    private final ArrayBlockingQueue<Boolean> pendingChange = new ArrayBlockingQueue<>(1);

    /** 한 번 깨어나면 저장소에 남은 작업을 모두 확인하므로 알림은 하나만 남긴다. */
    public void changed() {
        pendingChange.offer(true);
    }

    /** 사전을 갱신하는 동안 알림이 왔다면 기다리지 않고 바로 반환한다. */
    public void awaitChange() throws InterruptedException {
        pendingChange.take();
    }
}
