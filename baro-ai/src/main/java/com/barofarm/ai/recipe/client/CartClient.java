package com.barofarm.ai.recipe.client;

import com.barofarm.ai.recipe.dto.CartInfo;
import com.barofarm.dto.ResponseDto;
import java.util.UUID;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;

/** 쇼핑 서비스에 사용자 ID를 전달해 현재 장바구니를 조회한다. */
@FeignClient(
    name = "shopping-service",
    path = "/api/v1/carts"
)
public interface CartClient {

    @GetMapping
    ResponseDto<CartInfo> getCart(@RequestHeader("X-User-Id") UUID userId);
}
