package com.barofarm.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;

class RetiredRecommendationRoutesTest {

    private static final String BASE = "/api/v1/recommendations";
    private static final String ID = "acce8720-4cd2-414b-9b37-a04900657542";
    private static MockMvc mvc;

    @BeforeAll
    static void registerApplicationControllers() throws ClassNotFoundException {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        List<Object> controllers = new ArrayList<>();
        for (var bean : scanner.findCandidateComponents(AiApplication.class.getPackageName())) {
            controllers.add(mock(Class.forName(bean.getBeanClassName())));
        }
        mvc = MockMvcBuilders.standaloneSetup(controllers.toArray())
            .addPlaceholderValue("api.v1", "/api/v1")
            .build();
    }

    @Test
    @DisplayName("유사 상품 추천을 직접 조회하면 404를 반환한다")
    void similarProductsReturnNotFound() throws Exception {
        mvc.perform(get(BASE + "/similar/{id}", ID)).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("개인화 상품 추천을 직접 조회하면 404를 반환한다")
    void personalizedProductsReturnNotFound() throws Exception {
        mvc.perform(get(BASE + "/personalized/{id}", ID)).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("장바구니 레시피를 조회하면 등록된 컨트롤러가 요청을 받는다")
    void recipeLookupIsMapped() throws Exception {
        mvc.perform(get(BASE + "/recipes/{id}", ID))
            .andExpect(result -> assertThat(result.getHandler()).isInstanceOf(HandlerMethod.class));
    }

    @Test
    @DisplayName("레시피 대화를 보내면 등록된 컨트롤러가 요청을 받는다")
    void recipeChatIsMapped() throws Exception {
        mvc.perform(post(BASE + "/recipes/{id}/chat", ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"messages\":[\"레시피 추천\"]}"))
            .andExpect(result -> assertThat(result.getHandler()).isInstanceOf(HandlerMethod.class));
    }
}
