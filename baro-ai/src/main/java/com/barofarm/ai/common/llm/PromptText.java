package com.barofarm.ai.common.llm;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;

/** 기능별 리소스에서 모델 지시문을 줄바꿈까지 그대로 읽는다. */
public final class PromptText {
    private PromptText() { }

    public static String read(String path) {
        try {
            return new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new UncheckedIOException("프롬프트 읽기 실패: " + path, failure);
        }
    }
}
