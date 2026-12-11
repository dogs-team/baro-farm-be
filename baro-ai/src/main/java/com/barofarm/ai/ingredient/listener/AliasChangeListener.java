package com.barofarm.ai.ingredient.listener;

import com.barofarm.ai.ingredient.service.AliasChangeSignal;
import com.barofarm.ai.ingredient.service.IngredientAliasUpdateService;
import com.barofarm.ai.ingredient.service.PublishedIngredientAliases;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 시작할 때 남은 작업을 복구한다. 이후에는 변경 알림을 기다리고, 실패한 작업만 시간 간격을 두고 재시도한다. */
@Component
@Slf4j
@ConditionalOnProperty(name = "baro.recipe.ingredient-alias.enabled", havingValue = "true")
public class AliasChangeListener {
    private final AliasChangeSignal signal;
    private final IngredientAliasUpdateService updater;
    private final PublishedIngredientAliases aliases;
    private Thread worker;

    public AliasChangeListener(AliasChangeSignal signal, IngredientAliasUpdateService updater,
                               PublishedIngredientAliases aliases) {
        this.signal = signal;
        this.updater = updater;
        this.aliases = aliases;
    }

    @PostConstruct
    public void start() {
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
    public void stop() {
        if (worker != null) {
            worker.interrupt();
        }
    }
}
