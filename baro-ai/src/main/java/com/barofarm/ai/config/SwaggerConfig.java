package com.barofarm.ai.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 검색·추천 등 baro-ai가 노출하는 API의 OpenAPI 문서 정보를 설정한다. */
@Configuration
public class SwaggerConfig {

    @Bean
    public OpenAPI openAPI() {
        var info = new Info()
            .title("baro-farm-ai")
            .description("This is baro-farm-ai api");
        return new OpenAPI().info(info);
    }
}
