package com.barofarm.ai.search.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.ai.search.service.ProductReindexService;
import com.barofarm.ai.search.service.ProductReindexService.ReindexPageResult;
import com.barofarm.exception.CustomException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** 관리 토큰을 설정하지 않았거나 요청의 토큰이 일치하지 않으면 재색인을 거절하는지 확인한다. */
class ProductReindexControllerTest {

    private ProductReindexService reindexService;
    private ProductReindexController controller;

    @BeforeEach
    void setUp() {
        reindexService = mock(ProductReindexService.class);
        when(reindexService.reindexPage(anyInt(), anyInt()))
            .thenReturn(new ReindexPageResult(0, 20, 100, true));
        controller = new ProductReindexController(reindexService);
        ReflectionTestUtils.setField(controller, "adminToken", "secret");
    }

    @Test
    @DisplayName("토큰이 맞으면 재색인을 위임한다")
    void reindex_withValidToken() {
        assertThatCode(() -> controller.reindex("secret", 0, 20)).doesNotThrowAnyException();
        verify(reindexService).reindexPage(0, 20);
    }

    @Test
    @DisplayName("토큰이 없거나 다르면 403 — 서비스를 부르지 않는다")
    void reindex_withWrongToken() {
        for (String token : new String[] {null, "", "다른값"}) {
            assertThatThrownBy(() -> controller.reindex(token, 0, 20))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode").isEqualTo(SearchErrorCode.ADMIN_TOKEN_INVALID);
        }
        verify(reindexService, never()).reindexPage(anyInt(), anyInt());
    }

    @Test
    @DisplayName("서버에 토큰이 설정되지 않았으면 어떤 요청도 거절한다 — 빈 토큰끼리 맞는 것으로 보면 안 된다")
    void reindex_whenServerTokenNotConfigured() {
        for (String serverToken : new String[] {null, "", "   "}) {
            ReflectionTestUtils.setField(controller, "adminToken", serverToken);
            assertThatThrownBy(() -> controller.reindex(serverToken, 0, 20))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode").isEqualTo(SearchErrorCode.ADMIN_TOKEN_INVALID);
        }
        verify(reindexService, never()).reindexPage(anyInt(), anyInt());
    }

    @Test
    @DisplayName("서비스가 돌려준 진행 상황을 그대로 실어 보낸다 — 부르는 쪽이 hasNext로 반복한다")
    void reindex_passesThroughResult() {
        var body = controller.reindex("secret", 0, 20).data();
        assertThat(body.indexed()).isEqualTo(20);
        assertThat(body.totalProducts()).isEqualTo(100);
        assertThat(body.hasNext()).isTrue();
    }
}
