package com.yorijori.preference.controller;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import com.yorijori.preference.dto.AllergenSearchResponse;
import com.yorijori.preference.dto.OnboardingOptionsResponse;
import com.yorijori.preference.dto.OnboardingRequest;
import com.yorijori.preference.dto.OnboardingResponse;
import com.yorijori.preference.dto.OnboardingStatusResponse;
import com.yorijori.preference.service.OnboardingCatalog;
import com.yorijori.preference.service.OnboardingService;
import com.yorijori.common.security.ServiceRequestAuth;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

@RestController
public class OnboardingController {

    // 요청 타입 강제 변환과 중복 키 때문에 서로 다른 제출이 같은 명령으로 처리되지 않게 한다.
    private static final JsonMapper INPUT = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    private final OnboardingCatalog catalog;
    private final OnboardingService service;
    private final ServiceRequestAuth auth;

    public OnboardingController(OnboardingCatalog catalog, OnboardingService service, ServiceRequestAuth auth) {
        this.catalog = catalog;
        this.service = service;
        this.auth = auth;
    }

    @GetMapping("/api/v1/onboarding/options")
    public ApiResponse<OnboardingOptionsResponse> options(HttpServletRequest request) {
        ServiceRequestAuth.member(request);
        return ApiResponse.ok(catalog.options());
    }

    @GetMapping("/api/v1/allergens")
    public ApiResponse<AllergenSearchResponse> allergens(HttpServletRequest request,
            @RequestParam(defaultValue = "") String keyword) {
        ServiceRequestAuth.member(request);
        return ApiResponse.ok(catalog.search(keyword));
    }

    @PutMapping(value = "/api/v1/onboarding", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<OnboardingResponse> complete(
            HttpServletRequest httpRequest, @RequestHeader("Idempotency-Key") String key, @RequestBody byte[] body) {
        String user = ServiceRequestAuth.member(httpRequest);
        UUID command;
        OnboardingRequest request;
        try {
            command = UUID.fromString(key);
            request = INPUT.readValue(body, OnboardingRequest.class);
        } catch (IllegalArgumentException | JacksonException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        if (request == null || !command.toString().equalsIgnoreCase(key)) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        service.complete(user, command, request);
        return ApiResponse.ok(new OnboardingResponse(true));
    }

    @GetMapping("/internal/v1/users/{userId}/onboarding-status")
    public ApiResponse<OnboardingStatusResponse> status(
            @PathVariable String userId, HttpServletRequest request) {
        auth.requireInternal(request);
        return ApiResponse.ok(service.status(userId));
    }
}
