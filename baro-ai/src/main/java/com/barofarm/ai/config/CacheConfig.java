package com.barofarm.ai.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import java.util.concurrent.TimeUnit;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 캐시 설정.
 * Spring Boot 기본 폴백(ConcurrentMapCacheManager)은 TTL·최대 크기 제한이 없어
 * 무제한으로 쌓이므로 쓰지 않고, Caffeine으로 명시적으로 크기·TTL을 제한한다.
 */
@Configuration
@EnableCaching
public class CacheConfig {

    /**
     * 여러 사용자가 반복해서 입력하는 자동완성 접두어의 결과를 캐시한다.
     * 최대 1,000개를 담고 저장 후 5분이 지나면 만료하므로 판매 상태 변경은 그만큼 늦게 보일 수 있다.
     */
    @Bean
    public CacheManager cacheManager() {
        CaffeineCacheManager cacheManager = new CaffeineCacheManager("autocomplete");
        cacheManager.setCaffeine(
            Caffeine.newBuilder()
                .maximumSize(1_000)
                .expireAfterWrite(5, TimeUnit.MINUTES)
        );
        return cacheManager;
    }
}
