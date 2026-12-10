package com.barofarm.ai.common.ingredient.delta;

import com.barofarm.ai.common.ingredient.PublishedIngredientAliases;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Recover at startup, then block on local writer notifications. Only failed work is retried on a timer. */
@Component
@Slf4j
@ConditionalOnProperty(name = "baro.recipe.ingredient-alias.enabled", havingValue = "true")
class AliasChangeListener {
    private final AliasChangeSignal signal;
    private final IngredientAliasUpdater updater;
    private final PublishedIngredientAliases aliases;
    private Thread worker;

    AliasChangeListener(AliasChangeSignal signal, IngredientAliasUpdater updater, PublishedIngredientAliases aliases) {
        this.signal = signal;
        this.updater = updater;
        this.aliases = aliases;
    }

    @PostConstruct
    void start() {
        worker = Thread.ofPlatform().daemon().name("ingredient-alias-changes").start(this::listen);
    }

    private void listen() {
        try {
            long retryMillis = 1000;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    aliases.refresh();
                    while (!Thread.currentThread().isInterrupted() && updater.runOnce()) {
                        aliases.refresh();
                    }
                    aliases.refresh();
                    retryMillis = 1000;
                } catch (RuntimeException failure) {
                    log.warn("재료 사전 변경 처리 실패. {}ms 후 저장된 작업을 다시 확인합니다.", retryMillis, failure);
                    Thread.sleep(retryMillis);
                    retryMillis = Math.min(60000, retryMillis * 2);
                    continue;
                }
                signal.awaitChange();
            }
        } catch (InterruptedException closed) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    void stop() {
        if (worker != null) {
            worker.interrupt();
        }
    }
}
