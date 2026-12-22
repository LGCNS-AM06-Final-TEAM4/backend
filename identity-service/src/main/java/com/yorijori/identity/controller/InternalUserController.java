package com.yorijori.identity.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.identity.config.ApiPaths;
import com.yorijori.identity.config.SwaggerConfig;
import com.yorijori.identity.dto.UserBatchRequest;
import com.yorijori.identity.dto.UserBatchResponse;
import com.yorijori.identity.service.UserProfileService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "내부 API", description = "API-ID-I01 · 다른 서비스만 호출합니다. Gateway로는 부를 수 없습니다.")
@RestController
@RequestMapping(ApiPaths.INTERNAL_USERS)
@RequiredArgsConstructor
public class InternalUserController {

    private final UserProfileService userProfileService;

    @Operation(summary = "API-ID-I01 사용자 프로필 일괄 조회",
            description = "여러 사용자의 닉네임과 프로필 사진을 한 번에 조회합니다. "
                    + "찾은 사용자는 items, 찾지 못한 ID는 notFoundIds에 담고, 일부를 찾지 못해도 200입니다. "
                    + "탈퇴한 사용자는 items에 \"탈퇴한 사용자\"로 담고 사진은 null입니다.",
            security = @SecurityRequirement(name = SwaggerConfig.INTERNAL_KEY_SCHEME))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "TOO_MANY_IDS (userIds가 100개를 초과) / VALIDATION_ERROR (userIds 누락·형식 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "UNAUTHORIZED (내부 공유 키가 없거나 틀림)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "500", description = "INTERNAL_ERROR (예상하지 못한 서버 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/batch")
    public ApiResponse<UserBatchResponse> findProfiles(@Valid @RequestBody UserBatchRequest request) {
        return ApiResponse.ok(userProfileService.findProfiles(request.userIds()));
    }
}
