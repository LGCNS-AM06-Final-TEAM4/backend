package com.yorijori.identity.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.identity.config.ApiPaths;
import com.yorijori.identity.dto.MyProfileResponse;
import com.yorijori.identity.dto.NicknameAvailabilityResponse;
import com.yorijori.identity.dto.ProfileUpdateRequest;
import com.yorijori.identity.dto.ProfileUpdateResponse;
import com.yorijori.identity.dto.WithdrawalRequest;
import com.yorijori.identity.dto.WithdrawalResponse;
import com.yorijori.identity.service.ProfileUpdateService;
import com.yorijori.identity.service.UserProfileService;
import com.yorijori.identity.service.WithdrawalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@Tag(name = "회원", description = "API-ID-004~007 · 내 프로필 조회·수정, 닉네임 확인, 회원 탈퇴")
@RestController
@RequestMapping(ApiPaths.USERS)
@RequiredArgsConstructor
public class UserController {

    private static final String UNAUTHORIZED_DESC = "UNAUTHORIZED (로그인하지 않았거나 탈퇴한 사용자)";

    private final UserProfileService userProfileService;
    private final ProfileUpdateService profileUpdateService;
    private final WithdrawalService withdrawalService;
    private final RefreshTokenCookie refreshTokenCookie;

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

    @Operation(summary = "API-ID-006 내 프로필 수정",
            description = "닉네임과 프로필 사진 중 바꿀 항목만 보냅니다. 보내지 않은 항목은 그대로 둡니다. "
                    + "지금 쓰는 닉네임을 그대로 보내면 바꾸지 않은 것으로 봅니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "수정 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "INVALID_NICKNAME_FORMAT (닉네임 형식 오류) / "
            + "IMAGE_TYPE_NOT_ALLOWED (PNG·JPG·JPEG가 아님) / NO_CHANGES (바뀐 항목 없음) / VALIDATION_ERROR (요청 형식 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = UNAUTHORIZED_DESC,
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "NICKNAME_DUPLICATED (이미 쓰고 있는 닉네임)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "413", description = "IMAGE_TOO_LARGE (사진이 5MB를 넘음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "415", description = "UNSUPPORTED_MEDIA_TYPE (multipart/form-data가 아님)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "500", description = "INTERNAL_ERROR (예상하지 못한 서버 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE (사진을 저장하지 못함)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PatchMapping(value = "/me", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<ProfileUpdateResponse> updateMyProfile(
            @Parameter(hidden = true) @AuthenticationPrincipal String userId,
            @ModelAttribute ProfileUpdateRequest request) throws IOException {
        MultipartFile file = request.profileImage();
        byte[] image = isSelected(file) ? file.getBytes() : null;
        return ApiResponse.ok(profileUpdateService.update(userId, request.nickname(), image));
    }

    @Operation(summary = "API-ID-007 회원 탈퇴",
            description = "탈퇴 동의를 확인하고 계정을 바로 막습니다. 모든 기기의 로그인이 끊기고 refresh_token 쿠키가 만료됩니다. "
                    + "직접 올린 프로필 사진 파일도 지웁니다. 사진을 지우지 못해도 탈퇴는 성공으로 응답합니다. "
                    + "다른 서비스의 데이터는 응답한 뒤에 처리되므로 202는 탈퇴 접수를 뜻합니다. "
                    + "같은 소셜 계정으로 다시 로그인하면 예전 계정을 복구하지 않고 새 회원으로 가입됩니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "202", description = "탈퇴 접수",
            headers = @Header(name = HttpHeaders.SET_COOKIE, description = "refresh_token 쿠키 만료 (Max-Age=0)", schema = @Schema(type = "string")))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "WITHDRAWAL_NOT_AGREED (agreed가 true가 아님) / VALIDATION_ERROR (요청 본문 누락·형식 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = UNAUTHORIZED_DESC,
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "500", description = "WITHDRAWAL_FAILED (탈퇴 처리 실패. 계정은 그대로이므로 다시 시도할 수 있음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @ResponseStatus(HttpStatus.ACCEPTED)
    @DeleteMapping("/me")
    public ResponseEntity<ApiResponse<WithdrawalResponse>> withdraw(
            @Parameter(hidden = true) @AuthenticationPrincipal String userId,
            @RequestBody WithdrawalRequest request) {
        String requestId = withdrawalService.withdraw(userId, Boolean.TRUE.equals(request.agreed()));
        return ResponseEntity.accepted()
                .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.expire().toString())
                .body(ApiResponse.ok(new WithdrawalResponse(requestId)));
    }

    // 파일을 고르지 않은 폼은 이름 없는 빈 파일을 보냅니다.
    private static boolean isSelected(MultipartFile file) {
        return file != null && !(file.isEmpty() && !StringUtils.hasText(file.getOriginalFilename()));
    }
}
