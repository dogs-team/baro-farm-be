package com.barofarm.ai.common.llm;

/** 호출 목적에 따라 LlmClientConfig에 설정된 응답 대기 시간과 재시도 정책을 선택한다. */
public enum LlmCallKind {

    /** 사용자가 기다리는 추천 요청은 재시도하지 않으며 동시에 처리할 수 있는 건수를 제한한다. */
    INTERACTIVE,

    /** 상품 색인과 재료 별칭 검토는 추천과 별도로 처리하며 일시적인 오류가 나면 재시도한다. */
    BATCH
}
