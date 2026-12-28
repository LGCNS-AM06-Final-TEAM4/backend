package com.yorijori.identity.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.identity.config.ApiPaths;
import com.yorijori.identity.dto.MyProfileResponse;
import com.yorijori.identity.dto.NicknameAvailabilityResponse;
import com.yorijori.identity.service.UserProfileService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "회원", description = "API-ID-004~005 · 내 프로필 조회, 닉네임 확인")
@RestController
@RequestMapping(ApiPaths.USERS)
@RequiredArgsConstructor
public class UserController {

    private static final String UNAUTHORIZED_DESC = "UNAUTHORIZED (로그인하지 않았거나 탈퇴한 사용자)";

    private final UserProfileService userProfileService;

    @Operation(summary = "API-ID-004 내 프로필 조회",
            description = "로그인한 사용자의 닉네임, 프로필 사진, 소셜 로그인 제공자를 조회합니다. "
                    + "사용자는 access token으로 확인하므로 사용자 ID를 보내지 않습니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = UNAUTHORIZED_DESC,
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "500", description = "INTERNAL_ERROR (예상하지 못한 서버 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @GetMapping("/me")
    public ApiResponse<MyProfileResponse> findMyProfile(
            @Parameter(hidden = true) @AuthenticationPrincipal String userId) {
        return ApiResponse.ok(userProfileService.findMyProfile(userId));
    }

    @Operation(summary = "API-ID-005 닉네임 사용 가능 여부 확인",
            description = "닉네임의 형식(한글·영문·숫자 2~10자)과 중복을 확인합니다. 형식 오류와 중복도 200으로 응답하고 "
                    + "reason으로 구분합니다. 지금 쓰는 내 닉네임도 중복으로 응답하므로, 닉네임을 바꾸지 않았으면 호출하지 않습니다. "
                    + "닉네임을 예약하지는 않으므로 저장할 때 다시 검사합니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "확인 완료")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "VALIDATION_ERROR (nickname 누락)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = UNAUTHORIZED_DESC,
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "500", description = "INTERNAL_ERROR (예상하지 못한 서버 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @GetMapping("/nickname-availability")
    public ApiResponse<NicknameAvailabilityResponse> checkNickname(
            @Parameter(hidden = true) @AuthenticationPrincipal String userId,
            @Parameter(description = "확인할 닉네임", example = "요리왕") @RequestParam String nickname) {
        return ApiResponse.ok(userProfileService.checkNickname(userId, nickname));
    }
}
