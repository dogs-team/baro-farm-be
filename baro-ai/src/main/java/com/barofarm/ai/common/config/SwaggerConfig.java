package com.barofarm.ai.common.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 검색·추천 등 baro-ai가 노출하는 API의 OpenAPI 문서 정보를 설정한다. */
@Configuration
public class SwaggerConfig {

    /** 이 모듈의 제목과 설명을 담은 OpenAPI 빈을 등록한다. */
    @Bean
    public OpenAPI openAPI() {
        return new OpenAPI()
            .info(apiInfo());
    }

    /** Swagger 화면에 표시할 API 이름과 설명을 만든다. */
    private Info apiInfo() {
        return new Info()
            .title("baro-farm-ai")
            .description("This is baro-farm-ai api");
    }
}
