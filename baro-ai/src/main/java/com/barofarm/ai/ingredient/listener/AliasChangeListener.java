package com.barofarm.ai.ingredient.listener;

import com.barofarm.ai.ingredient.service.AliasChangeSignal;
import com.barofarm.ai.ingredient.service.IngredientAliasUpdateService;
import com.barofarm.ai.ingredient.service.PublishedIngredientAliases;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 서버가 시작되거나 변경 알림을 받으면 상품·레시피 변경과 관리자 요청을 재료 사전에 반영한다. */
@Component
@Slf4j
@ConditionalOnProperty(name = "baro.recipe.ingredient-alias.enabled", havingValue = "true")
public class AliasChangeListener {
    private static final long INITIAL_RETRY_MILLIS = 1_000L;
    private static final long MAX_RETRY_MILLIS = 60_000L;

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
            long retryMillis = INITIAL_RETRY_MILLIS;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    applyPendingChanges();
                    retryMillis = INITIAL_RETRY_MILLIS;
                } catch (RuntimeException failure) {
                    log.warn("재료 사전 변경 처리 실패. {}ms 후 저장된 작업을 다시 확인합니다.", retryMillis, failure);
                    // 저장소 장애가 계속될 때 요청이 몰리지 않도록 재시도 간격을 최대 1분까지 늘린다.
                    Thread.sleep(retryMillis);
                    retryMillis = Math.min(MAX_RETRY_MILLIS, retryMillis * 2);
                    // 새 상품이나 레시피가 등록되지 않아도 실패한 작업을 다시 확인해야 한다.
                    continue;
                }
                signal.awaitChange();
            }
        } catch (InterruptedException closed) {
            Thread.currentThread().interrupt();
        }
    }

    private void applyPendingChanges() {
        aliases.refresh();
        while (!Thread.currentThread().isInterrupted() && updater.runOnce()) {
            aliases.refresh();
        }
        // 마지막 확인 중에 새 사전이 게시되면 다음 알림까지 기다리지 않고 추천에 반영한다.
        aliases.refresh();
    }

    @PreDestroy
    public void stop() {
        if (worker != null) {
            worker.interrupt();
        }
    }
}
