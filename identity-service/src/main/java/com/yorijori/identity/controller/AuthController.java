package com.yorijori.identity.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.identity.config.ApiPaths;
import com.yorijori.identity.config.SwaggerConfig;
import com.yorijori.identity.dto.SocialLoginRequest;
import com.yorijori.identity.dto.SocialLoginResponse;
import com.yorijori.identity.dto.TokenRefreshResponse;
import com.yorijori.identity.service.AuthService;
import com.yorijori.identity.service.SocialLoginResult;
import com.yorijori.identity.service.TokenRefreshResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "인증", description = "API-ID-001~003 · 소셜 로그인, 토큰 재발급, 로그아웃")
@RestController
@RequestMapping(ApiPaths.AUTH)
@RequiredArgsConstructor
public class AuthController {

    private static final String COOKIE_DESC =
            "refresh_token 쿠키 (HttpOnly, Secure, SameSite=Strict, Path=/api/v1/auth, 기본 14일)";

    private final AuthService authService;
    private final RefreshTokenCookie refreshTokenCookie;

    @Operation(summary = "API-ID-001 소셜 로그인",
            description = "구글 인가 코드로 로그인합니다. 처음 로그인한 사용자는 바로 가입됩니다. "
                    + "access token은 응답 본문, refresh token은 쿠키로만 내려줍니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "로그인 성공",
            headers = @Header(name = HttpHeaders.SET_COOKIE, description = COOKIE_DESC, schema = @Schema(type = "string")))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "UNSUPPORTED_PROVIDER (지원하지 않는 provider) / VALIDATION_ERROR (authorizationCode 또는 redirectUri 누락·형식 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "OAUTH_FAILED (소셜 인증 실패)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "500", description = "INTERNAL_ERROR (예상하지 못한 서버 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE (기존 회원의 온보딩 완료 여부 조회 실패)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/oauth/{provider}/login")
    public ResponseEntity<ApiResponse<SocialLoginResponse>> login(
            @Parameter(description = "소셜 로그인 제공자. GOOGLE만 지원합니다(대문자).", example = "GOOGLE")
            @PathVariable String provider,
            @Valid @RequestBody SocialLoginRequest request) {
        SocialLoginResult result = authService.login(provider, request);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.create(result.refreshToken()).toString())
                .body(ApiResponse.ok(result.response()));
    }

    @Operation(summary = "API-ID-002 토큰 재발급",
            description = "refresh_token 쿠키로 새 access token과 새 refresh token을 발급합니다. "
                    + "이전 refresh token은 바로 무효화됩니다. 요청 본문은 없습니다. "
                    + "쿠키는 로그인에 성공하면 브라우저가 저장해 자동으로 보내므로 직접 넣지 않습니다.",
            security = @SecurityRequirement(name = SwaggerConfig.REFRESH_TOKEN_SCHEME))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "재발급 성공",
            headers = @Header(name = HttpHeaders.SET_COOKIE, description = COOKIE_DESC, schema = @Schema(type = "string")))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "INVALID_REFRESH_TOKEN (쿠키 없음, 만료, 위조, 끊긴 세션, 이미 재발급에 사용한 토큰)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "500", description = "INTERNAL_ERROR (예상하지 못한 서버 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/token/refresh")
    public ResponseEntity<ApiResponse<TokenRefreshResponse>> refresh(
            @Parameter(hidden = true)
            @CookieValue(name = RefreshTokenCookie.NAME, required = false) String refreshToken) {
        TokenRefreshResult result = authService.refresh(refreshToken);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.create(result.refreshToken()).toString())
                .body(ApiResponse.ok(result.response()));
    }

    @Operation(summary = "API-ID-003 로그아웃",
            description = "refresh_token 쿠키의 로그인 세션을 끊고 쿠키를 만료시킵니다. 다른 기기의 로그인은 유지됩니다. "
                    + "쿠키가 없거나 이미 끊긴 세션이어도 200으로 응답합니다. 요청 본문은 없습니다. "
                    + "저장 조합과 취향 기록은 지우지 않습니다.",
            security = @SecurityRequirement(name = SwaggerConfig.REFRESH_TOKEN_SCHEME))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "로그아웃 성공 (data는 null)",
            headers = @Header(name = HttpHeaders.SET_COOKIE, description = "refresh_token 쿠키 만료 (Max-Age=0)", schema = @Schema(type = "string")))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "UNAUTHORIZED (로그인하지 않았거나 access token 만료. 만료됐으면 재발급한 뒤 다시 호출)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "500", description = "INTERNAL_ERROR (예상하지 못한 서버 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Void>> logout(
            @Parameter(hidden = true)
            @CookieValue(name = RefreshTokenCookie.NAME, required = false) String refreshToken) {
        authService.logout(refreshToken);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.expire().toString())
                .body(ApiResponse.ok());
    }
}
