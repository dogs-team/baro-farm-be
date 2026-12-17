package com.barofarm.ai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;

/** 검색과 추천을 제공하는 바로팜 AI 서비스를 시작한다. */
@SpringBootApplication
@EnableFeignClients(basePackages = "com.barofarm.ai")
public class AiApplication {

    public static void main(String[] args) {
        SpringApplication.run(AiApplication.class, args);
    }
}
